// Эмуляция кода MMI3GApplication на файле GDB (p-code Ghidra, SH4).
// Аргументы: <файл .gdb> <адрес входа hex> [лимит шагов]
// Вход вызывается как f(obj), obj — обнулённый объект 64 КБ.
// Подмены:
//   0x08cb1600 (obj, off, dest, size) — синхронное чтение тома → байты файла;
//   0x080b5b98 — сообщение о нарушенной проверке: печать условия и текста;
//   журнал 0x09a318d4 — свой объект, «включён» только для уровней 2 и 4 (проверки);
//   внешние функции libc / operator new — на Java.
import ghidra.app.emulator.EmulatorHelper;
import ghidra.app.script.GhidraScript;
import ghidra.program.model.address.Address;
import ghidra.program.model.listing.Function;
import java.io.RandomAccessFile;
import java.util.*;

public class EmuGdb extends GhidraScript {
  EmulatorHelper emu;
  RandomAccessFile[] files; long[] fstart; // тома одного логического файла (.gdb, .gd2): сквозные смещения
  long flen;
  static final long HEAP0 = 0x60000000L; // начало кучи эмулятора
  long heap = HEAP0;
  static final long STACK = 0x7f000000L, RET = 0x7ff00000L, OBJ = 0x50000000L;
  static final long LDOBJ = 0x5f200000L, LDVT = 0x5f200100L, LDFN = 0x5f300000L;
  static final long LOGOBJ = 0x5f000000L, LOGVT = 0x5f000100L, LOGFN = 0x5f100000L;
  Map<Long, String> ext = new HashMap<>();
  Map<String, Integer> unknown = new TreeMap<>();
  int asserts = 0, reads = 0, artefacts = 0;
  // срабатывают одинаково на заводском файле — следствие обвязки (01.12), не данных
  static final Set<String> ARTEFACT = Set.of("wrong address of suchtabelle_standard", "Mutex %s more unlocks then locks");

  long r(String n) { return emu.readRegister(n).longValue() & 0xffffffffL; }
  void w(String n, long v) { emu.writeRegister(n, v & 0xffffffffL); }
  long arg(int i) throws Exception { // r4..r7, дальше стек
    if (i < 4) return r("r" + (4 + i));
    byte[] b = emu.readMemory(toAddr(r("r15") + 4L * (i - 4)), 4);
    return (b[0] & 0xff) | (b[1] & 0xff) << 8 | (b[2] & 0xff) << 16 | (long) (b[3] & 0xff) << 24;
  }
  void put32(long a, long v) { emu.writeMemory(toAddr(a), new byte[]{(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)}); }
  long get32(long a) { byte[] b = emu.readMemory(toAddr(a), 4); return (b[0] & 0xff) | (b[1] & 0xff) << 8 | (b[2] & 0xff) << 16 | (long) (b[3] & 0xff) << 24; }
  String str(long a) {
    if (a == 0) return "(null)";
    StringBuilder s = new StringBuilder();
    for (int i = 0; i < 300; i++) { byte c = emu.readMemory(toAddr(a + i), 1)[0]; if (c == 0) break; s.append((char) (c & 0xff)); }
    return s.toString();
  }
  void cstr(long a, String x) throws Exception { byte[] q = x.getBytes("latin1"); emu.writeMemory(toAddr(a), Arrays.copyOf(q, q.length + 1)); }
  Map<Long, Long> tls = new HashMap<>(); long tlsKeys = 0; // один поток
  Map<Long, Long> sizes = new HashMap<>();
  // За каждым блоком — запретная зона RED байт: запись в неё ловит overflow() (выход за блок кучи).
  static final long RED = 16;
  TreeMap<Long, Long> blk = new TreeMap<>();
  long alloc(long n) { sizes.put(heap, n); blk.put(heap, n); long p = heap; heap += ((n + 15) & ~15L) + RED; emu.writeMemory(toAddr(p), new byte[(int) Math.max(n, 1)]); return p; }

  // Ловушка выхода за блок кучи (05.12). Дамп 03.12: SIGSEGV в malloc libc (поток SEC,
  // CGrammarConverter) — список свободных блоков испорчен раньше, чужой записью за конец блока
  // (docs/boot.md, «Дамп 03.12»). На машине такая запись молча портит кучу; здесь — строка
  // «ВЫХОД ЗА БЛОК». Адрес записи [a, a+sz) сверяется с ближайшим блоком снизу: попал за его
  // конец, но не дальше запретной зоны — выход за блок.
  int overflows = 0;
  String overflowAt = null;
  // Освобождённые блоки (05.12): куча эмулятора адресов не переиспользует, поэтому запись в
  // освобождённый блок и повторный free видны без ложных срабатываний. Те же последствия на
  // машине — порча списка свободных блоков malloc.
  TreeMap<Long, Long> dead = new TreeMap<>();
  void heapErr(String s) { overflows++; overflowAt = s; if (overflows <= 20) println(s); }
  int frees = 0;
  void freed(long p) {
    frees++;
    if (p == 0) return;
    Long n = blk.remove(p);
    if (n != null) { dead.put(p, n); return; }
    if (dead.containsKey(p)) heapErr(String.format("ВЫХОД ЗА БЛОК %s: двойное освобождение 0x%x (pr=0x%x)", where, p, r("pr")));
    else if (p >= HEAP0 && p < heap) heapErr(String.format("ВЫХОД ЗА БЛОК %s: освобождение не начала блока 0x%x (pr=0x%x)", where, p, r("pr")));
  }
  void wrote(long pc, long a, long sz, String how) {
    if (a < HEAP0 || a >= heap || sz <= 0) return;
    var d = dead.floorEntry(a + sz - 1);
    if (d != null && a < d.getKey() + d.getValue()) {
      heapErr(String.format("ВЫХОД ЗА БЛОК %s: запись в освобождённый блок pc=0x%x %s адрес 0x%x размер %d, блок 0x%x размер %d (pr=0x%x)",
          where, pc, how, a, sz, d.getKey(), d.getValue(), r("pr")));
      return;
    }
    var e = blk.floorEntry(a + sz - 1);
    if (e == null) return;
    long b = e.getKey(), n = e.getValue();
    if (a + sz <= b + n || a >= b + ((n + 15) & ~15L) + RED) return;
    heapErr(String.format("ВЫХОД ЗА БЛОК %s: pc=0x%x %s адрес 0x%x размер %d, блок 0x%x размер %d (за концом на %d) (pr=0x%x)",
        where, pc, how, a, sz, b, n, a + sz - (b + n), r("pr")));
  }
  // Записи в память команды op (адрес и размер) — те же формы, что в check(), только запись
  void stores(long pc, int op) throws Exception {
    int hi = op >>> 12, n = (op >> 8) & 15, m = (op >> 4) & 15, lo = op & 15;
    long a = -1; int sz = 0;
    switch (hi) {
      case 0x0:
        if (lo >= 4 && lo <= 6) { sz = 1 << (lo - 4); a = R(0) + R(n); }            // mov.x Rm,@(R0,Rn)
        else if ((op & 0xFF) == 0xC3 || (op & 0xFF) == 0x73) { sz = 4; a = R(n); }  // movca.l, movco.l
        break;
      case 0x1: sz = 4; a = R(n) + lo * 4L; break;                                   // mov.l Rm,@(d,Rn)
      case 0x2:
        if (lo <= 2) { sz = 1 << lo; a = R(n); }                                     // mov.x Rm,@Rn
        else if (lo >= 4 && lo <= 6) { sz = 1 << (lo - 4); a = R(n) - sz; }         // mov.x Rm,@-Rn
        break;
      case 0x4: if (lo == 2 || lo == 3) { sz = 4; a = R(n) - 4; } break;              // sts.l/stc.l @-Rn
      case 0x8:
        if (n == 0) { sz = 1; a = R(m) + lo; }                                       // mov.b R0,@(d,Rn)
        else if (n == 1) { sz = 2; a = R(m) + lo * 2L; }                             // mov.w R0,@(d,Rn)
        break;
      case 0xC:
        if (n == 0) { sz = 1; a = r("gbr") + (op & 0xff); }
        else if (n == 1) { sz = 2; a = r("gbr") + (op & 0xff) * 2L; }
        else if (n == 2) { sz = 4; a = r("gbr") + (op & 0xff) * 4L; }
        break;
      case 0xF: {
        boolean dbl = false;
        try { dbl = ((r("fpscr") >> 20) & 1) != 0; } catch (Exception e) { }
        int fs = dbl ? 8 : 4;
        if (lo == 7) { sz = fs; a = R(0) + R(n); } else if (lo == 0xA) { sz = fs; a = R(n); } else if (lo == 0xB) { sz = fs; a = R(n) - fs; }
        break;
      }
      default: break;
    }
    if (sz > 0) wrote(pc, a & 0xffffffffL, sz, String.format("op=%04x", op));
  }
  void ret(long v) { w("r0", v); w("pc", r("pr")); }

  @Override
  public void run() throws Exception {
    String[] a = getScriptArgs();
    String[] fs = a[0].split("[,+]");
    files = new RandomAccessFile[fs.length]; fstart = new long[fs.length];
    for (int i = 0; i < fs.length; i++) { files[i] = new RandomAccessFile(fs[i], "r"); fstart[i] = flen; flen += files[i].length(); }
    long entry = Long.parseLong(a[1], 16);
    long limit = a.length > 2 ? Long.parseLong(a[2]) : 50_000_000L;
    for (Function f : currentProgram.getFunctionManager().getFunctions(true)) {
      Function t = f.isThunk() ? f.getThunkedFunction(true) : f;
      if (f.isExternal() || (f.isThunk() && t.isExternal())) ext.put(f.getEntryPoint().getOffset(), t.getName());
    }
    for (Function f : currentProgram.getFunctionManager().getExternalFunctions()) ext.put(f.getEntryPoint().getOffset(), f.getName());
    emu = new EmulatorHelper(currentProgram);
    w("r15", STACK);
    emu.writeMemory(toAddr(OBJ), new byte[0x10000]);
    put32(0x09a318d4L, LOGOBJ); put32(LOGOBJ, LOGVT);
    for (int i = 0; i < 64; i++) put32(LOGVT + 4L * i, LOGFN + 4L * i);
    // загрузчик тома (obj+0x640): в системе его ставит драйвер базы; здесь — заглушка, методы отвечают 1
    put32(OBJ + 0x640, LDOBJ); put32(LDOBJ, LDVT);
    for (int i = 0; i < 64; i++) put32(LDVT + 4L * i, LDFN + 4L * i);
    long rc = call(entry, limit, OBJ);
    println("открытие тома: r0=" + rc + " шагов " + steps + ", проверок " + asserts + ", чтений " + reads);
    if (a.length > 4) for (String ln : java.nio.file.Files.readAllLines(java.nio.file.Path.of(a[4]))) if (!ln.isBlank()) cells.add(ln.trim());
    if (a.length > 3) walk(Integer.parseInt(a[3]));
    println("итого: проверок " + asserts + " (артефактов обвязки " + artefacts + "), чтений " + reads + ", шагов " + steps + ", куча " + (heap - HEAP0) + " б");
    for (var e : unknown.entrySet()) println("незнакомая внешняя " + e.getKey() + " ×" + e.getValue());
    emu.dispose();
  }

  // Синхронная очередь заданий чтения: FUN_08cc4630(файл, off, 0, size, dest) → своё задание;
  // FUN_080b8f90(слот, задание, heap, объект) → прочитать, вызвать обработчик завершения 0x080b904c, вернуть 1.
  static final long TRAMP = 0x7ff10000L;
  long steps = 0;
  long[] trailPc = new long[32]; // последние pc — печатаются при сбое шага
  Map<Long, long[]> jobs = new HashMap<>();
  Deque<long[]> tramp = new ArrayDeque<>();
  String where = "";
  Set<String> cells = new HashSet<>(); // «уровень:ячейка» из 5-го аргумента; пусто — все

  long call(long fn, long limit, long... args) throws Exception {
    long sp = r("r15") - 0x40;
    for (int i = 4; i < args.length; i++) put32(sp + 4L * (i - 4), args[i]);
    for (int i = 0; i < Math.min(4, args.length); i++) w("r" + (4 + i), args[i]);
    w("r15", sp); w("pr", RET); w("pc", fn);
    long st0 = steps;
    while (steps - st0 < limit) {
      long pc = r("pc");
      if (pc == RET) { w("r15", sp + 0x40); return r("r0"); }
      if (pc == TRAMP) { long[] t = tramp.pop(); w("r0", t[1]); w("pc", t[0]); continue; }
      if (pc >= LOGFN && pc < LOGFN + 256) { long lv = r("r5"); ret(pc - LOGFN == 0x14 && (lv == 2 || lv == 4) ? 1 : 0); continue; }
      if (pc >= LDFN && pc < LDFN + 256) { ret(1); continue; }
      if (pc == 0x080b5b98L) {
        long fr = r("r4"); String msg = str(r("r5"));
        if (ARTEFACT.contains(msg)) { artefacts++; ret(0); continue; }
        asserts++;
        println("ПРОВЕРКА " + where + ": " + str(r("r5")) + " | условие: " + str(get32(fr + 12)) + " | pr=0x" + Long.toHexString(r("pr")));
        ret(0); continue;
      }
      if (pc == 0x08cb1600L) { ret(readTo(arg(1), arg(3), arg(2)) ? 1 : 0); continue; }
      if (pc == 0x08cc4630L) { // поля как у FUN_08cc4630/FUN_08cc4260: +0xbc+0x14 файл, +0x18 куда, +0x1c off, +0x20 0, +0x24 size
        long j = alloc(0x200); jobs.put(j, new long[]{arg(1), arg(3), arg(4)});
        put32(j + 0xd0, arg(0)); put32(j + 0xd4, arg(4)); put32(j + 0xd8, arg(1)); put32(j + 0xdc, arg(2)); put32(j + 0xe0, arg(3));
        ret(j); continue; }
      if (pc == 0x080b8f90L) {
        long slot = arg(0), job = arg(1), obj = arg(3); long[] jb = jobs.remove(job);
        boolean ok = jb != null && readTo(jb[0], jb[1], jb[2]);
        put32(job + 0xc, ok ? 1 : 0); put32(job + 0x1c, obj); put32(job + 0x20, slot);
        emu.writeMemory(toAddr(job + 4), new byte[]{1, 0}); emu.writeMemory(toAddr(slot + 4), new byte[]{1, 0});
        tramp.push(new long[]{r("pr"), 1});
        w("r4", job); w("pr", TRAMP); w("pc", 0x080b904cL); continue;
      }
      if (pc == 0x080b7830L) { ret(alloc(arg(1))); continue; } // CHeapManagement::alloc_object(heap, size, flag) → своя куча
      if (hook(pc)) continue;
      String n = ext.get(pc);
      if (n != null) { if (!libc(n)) { unknown.merge(n, 1, Integer::sum); ret(0); } continue; }
      if (misaligned(pc)) return -3;
      { int op = op16(pc); stores(pc, op); if (delayed(op)) stores(pc + 2, op16(pc + 2)); }
      trailPc[(int) (steps & 31)] = pc;
      if (!emu.step(monitor)) {
        println("ОШИБКА " + where + " на 0x" + Long.toHexString(pc) + ": " + emu.getLastError());
        StringBuilder t = new StringBuilder("  последние pc:");
        for (int i = 1; i <= 32; i++) { long p = trailPc[(int) ((steps + i) & 31)]; if (p != 0) t.append(' ').append(Long.toHexString(p)); }
        println(t + " | pr=0x" + Long.toHexString(r("pr")));
        return -1; }
      steps++;
    }
    println("ЛИМИТ шагов " + where + ", pc=0x" + Long.toHexString(r("pc")));
    return -2;
  }

  boolean readTo(long off, long size, long dest) throws Exception {
    reads++;
    if (off < 0 || size < 0 || off + size > flen || size > 64 << 20) { println("ЧТЕНИЕ мимо файла " + where + " off=" + off + " size=" + size); return false; }
    byte[] buf = new byte[(int) size];
    for (int k = 0, i = files.length - 1; k < size; ) { // побайтно по томам
      long o = off + k; while (fstart[i] > o) i--; while (i + 1 < files.length && fstart[i + 1] <= o) i++;
      long n = Math.min(size - k, (i + 1 < files.length ? fstart[i + 1] : flen) - o);
      files[i].seek(o - fstart[i]); files[i].readFully(buf, k, (int) n); k += n;
    }
    if (size > 0) emu.writeMemory(toAddr(dest), buf);
    return true;
  }

  // Обход: уровни → кластеры (loadObject 0x08cae6bc) → тайлы (метод кластера +0x2c = 0x08cafe50)
  // → итератор элементов (0x08cb4b04 / 0x08cb3f90). maxCl — предел кластеров на уровень (0 — все).
  void walk(int maxCl) throws Exception {
    int levels = (int) (get32(OBJ + 0x4a4) & 0xffff);
    long cell = alloc(16), it = alloc(0x2000);
    int tilesAll = 0, tilesBad = 0;
    for (int l = 0; l < levels; l++) {
      long lv = get32(OBJ + 0x4a8 + 4L * l);
      if (lv == 0) continue;
      int cx = (int) (get32(lv + 0x7c) & 0xffff), cy = (int) (get32(lv + 0x80) & 0xffff);
      int ncl = cx * cy, done = 0, tl = 0, bad = 0;
      for (int c = 0; c < ncl && (maxCl == 0 || done < maxCl || !cells.isEmpty()); c++) {
        long rec = lv + 0x3f0 + 0x14L * c, slot = rec + 0xc;
        if (get32(rec) == 0 && get32(rec + 4) == 0) continue; // пустой кластер
        if (!cells.isEmpty() && !cells.contains(l + ":" + c)) continue;
        where = "L" + l + " кл" + c;
        call(0x08cae6bcL, 50_000_000L, lv, slot, c);
        long cl = get32(slot);
        if (cl == 0) { println("кластер не загрузился " + where); continue; }
        done++;
        int nt = (int) (get32(cl + 0x50) >>> 16 & 0xffff);
        long recs = get32(cl + 0x3c);
        for (int t = 0; t < nt; t++) {
          where = "L" + l + " кл" + c + " т" + t;
          long ts = recs + 0x18L * t + 0x10;
          put32(cell, t); put32(cell + 4, lv);
          int a0 = asserts;
          long ok = call(0x08cafe50L, 20_000_000L, cl, ts, cell);
          long tile = get32(ts);
          tl++; tilesAll++;
          if (tile == 0) { if (ok != 0) println("тайл пуст при r0=" + ok + " " + where); continue; }
          put32(cell + 8, tile);
          emu.writeMemory(toAddr(it), new byte[0x2000]);
          call(0x08cb4b04L, 5_000_000L, it, cell + 8);
          long want = get32(it + 0x5c);
          long got = 0, r0;
          while ((r0 = call(0x08cb3f90L, 5_000_000L, it)) == 1) { got++; if (got > 100000) break; }
          if (got != want || asserts != a0 || r0 < 0) { bad++; tilesBad++; println("ТАЙЛ " + where + ": элементов " + got + " из " + want + (r0 < 0 ? " (сбой)" : "")); }
        }
      }
      println("уровень " + l + ": кластеров " + ncl + " (" + cx + "×" + cy + "), загружено " + done + ", тайлов " + tl + ", плохих " + bad);
    }
    println("тайлов всего " + tilesAll + ", плохих " + tilesBad);
  }

  boolean hook(long pc) throws Exception { return false; } // подмены наследников (EmuXac)

  // Ловушка выравнивания SH-4. SLEIGH читает память с любого адреса, а SH-4 на
  // mov.w с нечётного и mov.l с некратного 4 бросает исключение — на машине это
  // SIGBUS (дамп 04.12: xac_get_names_of_vector, 0x0827467e, docs/boot.md).
  // Перед шагом разбираем команду (и команду слота задержки: SLEIGH исполняет её
  // вместе с переходом) и сверяем адрес обращения с размером.
  int sigbus = 0;
  String sigbusAt = null;
  boolean misaligned(long pc) throws Exception {
    int op = op16(pc);
    if (check(pc, op)) return true;
    if (delayed(op) && check(pc + 2, op16(pc + 2))) return true;
    return false;
  }
  int op16(long a) { byte[] b = emu.readMemory(toAddr(a), 2); return (b[0] & 0xff) | (b[1] & 0xff) << 8; }
  static boolean delayed(int op) {
    int hi = op >>> 12, lo8 = op & 0xff;
    if (hi == 0xA || hi == 0xB) return true;                         // bra, bsr
    if ((op & 0xFF00) == 0x8D00 || (op & 0xFF00) == 0x8F00) return true; // bt/s, bf/s
    if (hi == 0x4 && (lo8 == 0x2B || lo8 == 0x0B)) return true;      // jmp, jsr
    if (hi == 0x0 && (lo8 == 0x23 || lo8 == 0x03)) return true;      // braf, bsrf
    return op == 0x000B || op == 0x002B;                              // rts, rte
  }
  long R(int i) { return r("r" + i); }
  // → true, если команда обращается к памяти по невыровненному адресу
  boolean check(long pc, int op) throws Exception {
    int hi = op >>> 12, n = (op >> 8) & 15, m = (op >> 4) & 15, lo = op & 15;
    long a = -1; int sz = 0;
    switch (hi) {
      case 0x0:
        if (lo >= 4 && lo <= 6) { sz = 1 << (lo - 4); a = R(0) + R(n); }            // mov.x Rm,@(R0,Rn)
        else if (lo >= 0xC && lo <= 0xE) { sz = 1 << (lo - 0xC); a = R(0) + R(m); } // mov.x @(R0,Rm),Rn
        else if ((op & 0xFF) == 0xC3 || (op & 0xFF) == 0x63 || (op & 0xFF) == 0x73) { sz = 4; a = R(n); } // movca.l, movli.l, movco.l
        else if (lo == 0xF) { sz = 4; if (R(m) % 4 != 0) a = R(m); else a = R(n); } // mac.l @Rm+,@Rn+
        break;
      case 0x1: sz = 4; a = R(n) + lo * 4L; break;                                   // mov.l Rm,@(d,Rn)
      case 0x2:
        if (lo <= 2) { sz = 1 << lo; a = R(n); }                                     // mov.x Rm,@Rn
        else if (lo >= 4 && lo <= 6) { sz = 1 << (lo - 4); a = R(n) - sz; }         // mov.x Rm,@-Rn
        break;
      case 0x4:
        if (lo == 6 || lo == 7) { sz = 4; a = R(n); }                                // lds.l/ldc.l @Rm+
        else if (lo == 2 || lo == 3) { sz = 4; a = R(n) - 4; }                       // sts.l/stc.l @-Rn
        else if (lo == 0xF) { sz = 2; if (R(m) % 2 != 0) a = R(m); else a = R(n); }  // mac.w
        break;
      case 0x5: sz = 4; a = R(m) + lo * 4L; break;                                   // mov.l @(d,Rm),Rn
      case 0x6:
        if (lo <= 2) { sz = 1 << lo; a = R(m); }                                     // mov.x @Rm,Rn
        else if (lo >= 4 && lo <= 6) { sz = 1 << (lo - 4); a = R(m); }              // mov.x @Rm+,Rn
        break;
      case 0x8:
        if (n == 1) { sz = 2; a = R(m) + lo * 2L; }                                  // mov.w R0,@(d,Rn)
        else if (n == 5) { sz = 2; a = R(m) + lo * 2L; }                             // mov.w @(d,Rm),R0
        break;
      case 0xC:
        if (n == 1 || n == 5) { sz = 2; a = r("gbr") + (op & 0xff) * 2L; }
        else if (n == 2 || n == 6) { sz = 4; a = r("gbr") + (op & 0xff) * 4L; }
        break;
      case 0xF: {
        boolean dbl = false;
        try { dbl = ((r("fpscr") >> 20) & 1) != 0; } catch (Exception e) { }
        int fs = dbl ? 8 : 4;
        if (lo == 6 || lo == 8 || lo == 9) { sz = fs; a = lo == 6 ? R(0) + R(m) : R(m); }
        else if (lo == 7 || lo == 0xA) { sz = fs; a = lo == 7 ? R(0) + R(n) : R(n); }
        else if (lo == 0xB) { sz = fs; a = R(n) - fs; }
        break;
      }
      default: break;
    }
    a &= 0xffffffffL;
    if (sz <= 1 || a < 0 || a % sz == 0) return false;
    sigbus++;
    sigbusAt = String.format("SIGBUS %s: pc=0x%x op=%04x адрес 0x%x размер %d (pr=0x%x)", where, pc, op, a, sz, r("pr"));
    println(sigbusAt);
    return true;
  }

  boolean libc(String n) throws Exception {
    if (n.matches("__mov(str|mem)SI\\d+(_i4)?")) { // копия N байт из r5 в r4
      int k = Integer.parseInt(n.replaceAll("\\D*(\\d+).*", "$1"));
      wrote(r("pr"), arg(0), k, n);
      emu.writeMemory(toAddr(arg(0)), emu.readMemory(toAddr(arg(1)), k)); ret(arg(0)); return true; }
    switch (n) {
      case "strcpy": { String x = str(arg(1)); wrote(r("pr"), arg(0), x.length() + 1, n); cstr(arg(0), x); ret(arg(0)); return true; }
      case "strcat": { String x = str(arg(0)) + str(arg(1)); wrote(r("pr"), arg(0), x.length() + 1, n); cstr(arg(0), x); ret(arg(0)); return true; }
      case "strncpy": { String x = str(arg(1)); long k = arg(2); byte[] b = new byte[(int) k]; wrote(r("pr"), arg(0), k, n);
        byte[] q = x.getBytes("latin1"); System.arraycopy(q, 0, b, 0, (int) Math.min(q.length, k)); emu.writeMemory(toAddr(arg(0)), b); ret(arg(0)); return true; }
      case "strncmp": { String x = str(arg(0)), y = str(arg(1)); int k = (int) arg(2);
        ret(x.substring(0, Math.min(k, x.length())).compareTo(y.substring(0, Math.min(k, y.length())))); return true; }
      case "stricmp": case "strcasecmp": ret(str(arg(0)).compareToIgnoreCase(str(arg(1)))); return true;
      case "__udivdi3_i4": case "__udivdi3": case "__umoddi3_i4": case "__umoddi3": { // r4:r5 / r6:r7 (младшее слово первым) → r0:r1
        long x = arg(0) | arg(1) << 32, y = arg(2) | arg(3) << 32;
        long q = y == 0 ? 0 : n.contains("mod") ? Long.remainderUnsigned(x, y) : Long.divideUnsigned(x, y);
        w("r1", q >>> 32); ret(q & 0xffffffffL); return true; }
      case "strtol": case "strtoul": { // (строка, &конец, основание)
        long p = arg(0), base = arg(2); String x = str(p); int i = 0;
        while (i < x.length() && Character.isWhitespace(x.charAt(i))) i++;
        int st = i; if (i < x.length() && (x.charAt(i) == '-' || x.charAt(i) == '+')) i++;
        if (base == 0) base = x.startsWith("0x", i) || x.startsWith("0X", i) ? 16 : x.startsWith("0", i) && i + 1 < x.length() ? 8 : 10;
        if (base == 16 && (x.startsWith("0x", i) || x.startsWith("0X", i))) i += 2;
        int d0 = i; while (i < x.length() && Character.digit(x.charAt(i), (int) base) >= 0) i++;
        long v = 0; try { if (i > d0) v = Long.parseLong(x.substring(d0, i), (int) base); } catch (Exception e) {}
        if (st < x.length() && x.charAt(st) == '-') v = -v;
        if (arg(1) != 0) put32(arg(1), i > d0 ? p + i : p);
        ret(v); return true; }
      case "atomic_add": { long p = arg(0); put32(p, get32(p) + arg(1)); ret(0); return true; }
      case "atomic_sub": { long p = arg(0); put32(p, get32(p) - arg(1)); ret(0); return true; }
      case "pthread_key_create": put32(arg(0), ++tlsKeys); ret(0); return true;
      case "pthread_setspecific": tls.put(arg(0), arg(1)); ret(0); return true;
      case "pthread_getspecific": ret(tls.getOrDefault(arg(0), 0L)); return true;
      case "atexit": ret(0); return true;
      case "memcpy": case "memmove": {
        long d = arg(0), s = arg(1), k = arg(2); wrote(r("pr"), d, k, n);
        if (k > 0) emu.writeMemory(toAddr(d), emu.readMemory(toAddr(s), (int) k));
        ret(d); return true; }
      case "memset": {
        long d = arg(0), c = arg(1), k = arg(2); wrote(r("pr"), d, k, n); byte[] b = new byte[(int) k]; Arrays.fill(b, (byte) c);
        if (k > 0) emu.writeMemory(toAddr(d), b); ret(d); return true; }
      case "memcmp": {
        long p = arg(0), q = arg(1), k = arg(2); byte[] x = emu.readMemory(toAddr(p), (int) k), y = emu.readMemory(toAddr(q), (int) k);
        int c = 0; for (int i = 0; i < k && c == 0; i++) c = (x[i] & 0xff) - (y[i] & 0xff); ret(c); return true; }
      case "strlen": ret(str(arg(0)).length()); return true;
      case "strcmp": ret(str(arg(0)).compareTo(str(arg(1)))); return true;
      case "malloc": case "__malloc": case "_Znwj": case "_Znaj": case "__builtin_new": case "__builtin_vec_new": ret(alloc(arg(0))); return true;
      case "calloc": ret(alloc(arg(0) * arg(1))); return true;
      case "__get_errno_ptr": ret(0x5e000000L); return true;
      case "getenv": case "signal": ret(0); return true;
      case "__tls": ret(0x5d000000L); return true;
      case "__udivsi3_i4": case "__udivsi3": { long x = arg(0), y = arg(1), q = y == 0 ? 0 : Long.divideUnsigned(x, y); w("fpul", q); ret(q); return true; } // результат и в FPUL: код читает sts fpul
      case "__sdivsi3_i4": case "__sdivsi3": { int x = (int) arg(0), y = (int) arg(1); long q = y == 0 ? 0 : x / y; w("fpul", q); ret(q); return true; }
      case "abs": ret(Math.abs((int) arg(0))); return true;
      case "pthread_self": ret(1); return true;
      case "_msize": ret(sizes.getOrDefault(arg(0), 0L)); return true;
      case "atomic_add_value": { long p = arg(0), v = get32(p); put32(p, v + arg(1)); ret(v); return true; }
      case "atomic_sub_value": { long p = arg(0), v = get32(p); put32(p, v - arg(1)); ret(v); return true; }
      case "pthread_once": { // (once, init): вызвать init один раз — здесь просто пометить
        long o = arg(0); if (get32(o) == 0) { put32(o, 1); w("pc", arg(1)); /* init вернётся в pr вызывающего */ return true; }
        ret(0); return true; }
      case "free": case "__free": case "_ZdlPv": case "_ZdaPv": case "__builtin_delete": case "__builtin_vec_delete": freed(arg(0)); ret(0); return true;
      case "pthread_mutex_lock": case "pthread_mutex_unlock": ret(0); return true;
    }
    return false;
  }
}
