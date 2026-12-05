// Эмуляция открытия LIT и CXacDb из состояния NDL FUN_08236158 (ядро EmuXac/EmuGdb).
// Аргументы: <каталог набора> <лимит шагов на вход> [lwt — ещё статические конструкторы, куча NDL и openLit потока LIT]
// LIT — логический файл из записей FLDB pkgdb/LIT*/*.db по порядку томов (у завода
// .LIT+.LI2+.LI3+.LI4, сквозные смещения), чтение — FUN_08cc468c.
import java.io.RandomAccessFile;
import java.util.*;

public class EmuLit extends EmuXac {
  static final long FLIT = 0x5f400000L, FVT = 0x5f400100L, FFN = 0x5f500000L; // объект файла LIT
  static final long FXAC = 0x5f410000L; // объект «каталог XAC»: метод +8 — имя базы
  List<Ent> lit = new ArrayList<>(); long litLen = 0;
  String own = ""; int named = 0;
  long heapObj = FLIT; // «файл» lit_open/CXacDb: по коду это куча NDL Loader+0xc (FUN_08236158); без lwt — поддельный объект

  void readLit(long off, long size, long dest) throws Exception {
    byte[] b = new byte[(int) size]; int k = 0; long base = 0;
    for (Ent e : lit) {
      if (k < size && off + k < base + e.size()) {
        long o = off + k - base; int n = (int) Math.min(size - k, e.size() - o);
        e.f().seek(e.off() + o); e.f().readFully(b, k, n); k += n;
      }
      base += e.size();
    }
    if (k < size) println("ЧТЕНИЕ LIT мимо файла off=" + off + " size=" + size);
    if (size > 0) emu.writeMemory(toAddr(dest), b);
  }

  @Override
  boolean hook(long pc) throws Exception {
    if (pc == 0x08cc468cL) { // (загрузчик, файл, off, 0, size, куда) → 1
      long f = arg(1), off = arg(2), size = arg(4), dest = arg(5); reads++;
      if (f != FLIT && f != heapObj) { println("чтение 0x08cc468c чужого файла 0x" + Long.toHexString(f)); ret(0); return true; }
      if (reads < 30) println("  LIT off=" + off + " size=" + size);
      readLit(off, size, dest); ret(1); return true; }
    if (pc == 0x08cf5170L) { // чтение по имени: сначала печать аргументов
      StringBuilder s = new StringBuilder("чтение по имени:");
      for (int i = 0; i < 8; i++) { long v = arg(i); s.append(" a" + i + "=0x" + Long.toHexString(v)); }
      for (int i = 0; i < 8; i++) { long v = arg(i); if (v > 0x08000000L && v < 0x7f000000L) { String t = str(v); if (t.length() > 2 && t.chars().allMatch(c -> c >= 32 && c < 127)) s.append(" [a" + i + "='" + t + "']"); } }
      if (++named <= 3) println(s.toString());
      return readByName();
    }
    if (pc >= FFN && pc < FFN + 0x100) { // методы поддельных объектов файла
      int m = (int) (pc - FFN);
      if (m == 8) { cstr(arg(1), "EJ211"); println("метод +8: имя базы → EJ211"); ret(arg(1)); return true; }
      println("метод файла +" + m + " (r5=0x" + Long.toHexString(arg(1)) + ")"); ret(0); return true; }
    return super.hook(pc);
  }

  // FUN_08cf5170(объект, файл, имя, size, off, 0, куда) — по прогону 01.12
  boolean readByName() throws Exception {
    long name = arg(2), size = arg(3), off = arg(4), dest = arg(6);
    String n = str(name); // пустое имя — собственный файл CXacDb, .xah (догадка по прогону: обход разделов .xah)
    if (n.isEmpty()) n = own; else if (own.isEmpty()) own = n;
    // имя по висячему указателю стека: буфер имени .xah к этому времени занят именем .ras; чтение
    // разделов .xah (off > 0) у обоих наборов идёт так — артефакт обвязки (догадка, 01.12)
    if (n.toLowerCase().endsWith(".ras") && off > 0) n = own;
    // с настоящей кучей NDL (режим lwt) тот же висячий буфер даёт мусор вместо имени — та же подмена (ЭМУ, догадка)
    if (off > 0 && byName(n) == null && !own.isEmpty()) n = own;
    Ent e = byName(n);
    if (named <= 60) println("  по имени: имя@0x" + Long.toHexString(name) + " '" + str(name) + "' → " + n + " off=" + off + " size=" + size);
    if (e == null || size <= 0 || size > 64 << 20 || off < 0 || off + size > e.size()) { println("  не прочитано: '" + n + "' off=" + off + " size=" + size); ret(0); return true; }
    byte[] b = new byte[(int) size]; e.f().seek(e.off() + off); e.f().readFully(b, 0, (int) Math.min(size, e.size() - off));
    emu.writeMemory(toAddr(dest), b); reads++; ret(1); return true;
  }

  // Задания чтения кучи (EmuGdb: 0x08cc4630 → 0x080b8f90) здесь идут только к LIT
  @Override
  boolean readTo(long off, long size, long dest) throws Exception {
    if (off < 0 || size < 0 || off + size > litLen || size > 64 << 20) { println("ЧТЕНИЕ LIT мимо файла " + where + " off=" + off + " size=" + size); return false; }
    reads++; readLit(off, size, dest); return true;
  }

  @Override
  public void run() throws Exception {
    String[] a = getScriptArgs();
    long limit = Long.parseLong(a[1]);
    for (var f : currentProgram.getFunctionManager().getFunctions(true)) {
      var t = f.isThunk() ? f.getThunkedFunction(true) : f;
      if (f.isExternal() || (f.isThunk() && t.isExternal())) ext.put(f.getEntryPoint().getOffset(), t.getName());
    }
    for (var f : currentProgram.getFunctionManager().getExternalFunctions()) ext.put(f.getEntryPoint().getOffset(), f.getName());
    emu = new ghidra.app.emulator.EmulatorHelper(currentProgram);
    w("r15", STACK);
    put32(0x09a318d4L, LOGOBJ); put32(LOGOBJ, LOGVT);
    for (int i = 0; i < 64; i++) put32(LOGVT + 4L * i, LOGFN + 4L * i);
    for (long o : new long[]{FLIT, FXAC}) { put32(o, FVT); }
    for (int i = 0; i < 64; i++) put32(FVT + 4L * i, FFN + 4L * i);
    mount(new java.io.File(a[0]));
    var dirs = new java.io.File(a[0], "pkgdb").listFiles((d, n) -> n.matches("LIT\\d*"));
    Arrays.sort(dirs, Comparator.comparing(java.io.File::getName));
    for (var d : dirs) for (var f : Objects.requireNonNull(d.listFiles((x, n) -> n.endsWith(".db")))) {
      var raf = new RandomAccessFile(f, "r"); byte[] e = new byte[36]; raf.seek(0x220); raf.readFully(e);
      Ent en = new Ent(f.getName(), raf, le(e, 0), le(e, 4)); lit.add(en); litLen += en.size();
    }
    println("LIT: томов " + lit.size() + ", " + litLen + " б");
    boolean lwt = Arrays.asList(a).contains("lwt"); // шаг потока LIT (docs/boot.md, «Поток LIT»)
    // Статические конструкторы, как в EmuBoot (.ctors 0x09a2acd8…0x09a2db44, обратный порядок) — только для шага LWT.
    if (lwt) { long c0 = steps; int bad = 0;
      for (long p = 0x09a2db44L; p >= 0x09a2acd8L; p -= 4) { where = "ctor"; long r = call(get32(p), 2_000_000L); if (r == -1 || r == -2 || r == -3) bad++; }
      println("статические конструкторы: сбоев " + bad + ", шагов " + (steps - c0) + ", проверок " + asserts); where = ""; }
    call(0x08e87b04L, limit); // поток нав-ядра
    long ld = 0;
    if (lwt) { // загрузчик NDL и его куча настоящим кодом: синглтон 0x08210bac, FUN_0823674c (область 7 не задана → куча new)
      where = "Loader"; ld = call(0x08210bacL, limit);
      where = "куча NDL"; long hs = steps; call(0x0823674cL, limit, ld); heapObj = get32(ld + 0xc);
      println(String.format("куча NDL (FUN_0823674c): загрузчик 0x%x, куча 0x%x, шагов %d, проверок %d", ld, heapObj, steps - hs, asserts)); where = ""; }
    long st = alloc(16);
    // длина LIT — u64 на стеке, r7 пуст. FUN_08236158 (0x082361ac…0x082361ba) кладёт сюда константу *0x09425d54 =
    // 0x0001000000000000 (2^48), а не длину файла; без lwt — прежняя настоящая длина (для сравнения прогонов)
    long lenLo = lwt ? get32(0x09425d54L) : litLen & 0xffffffffL, lenHi = lwt ? get32(0x09425d58L) : litLen >>> 32;
    long rc = call(0x08cc4f58L, limit, 0x09bde22cL, heapObj, st, 0, lenLo, lenHi);
    println("lit_open: r0=0x" + Long.toHexString(rc) + " статус " + get32(st) + ", шагов " + steps + ", проверок " + asserts + ", чтений " + reads);
    long litObj = rc, st0 = steps;
    rc = call(0x08cf4014L, limit, heapObj, FXAC);
    println("CXacDb (0x08cf4014): r0=0x" + Long.toHexString(rc) + ", шагов " + (steps - st0) + ", проверок " + asserts);
    long xrc = rc;
    // Поток LIT (LWT) при старте (docs/boot.md, «Поток LIT»): вход 0x08f06830 строит статический
    // CLwtManager 0x09d51024 (0x08f0930c), checkLIT 0x08f088a4 ждёт состояния загрузчика NDL
    // (синглтон 0x08210bac, +4 == 2 — его ставит FUN_08236158 после «LIT opened»/«XACDB opened»),
    // затем openLit 0x08f08408 — читает LIT и зовёт метод +8 у 15 своих объектов.
    // ЭМУ: поля загрузчика ставим сами, поток и очереди не запускаем.
    if (lwt) {
    // как FUN_08236158: +0x14 — результат lit_open (главный каталог LIT), +0x18 — CXacDb, +4 = 2
    if (ld != 0 && ld < 0xf0000000L) { put32(ld + 0x14, litObj); put32(ld + 0x18, xrc); put32(ld + 4, 2); }
    where = "CLwtManager ctor";
    long s1 = steps; long crc = call(0x08f0930cL, limit, 0x09d51024L);
    println(String.format("CLwtManager (0x08f0930c): r0=0x%x, загрузчик 0x%x, шагов %d, проверок %d, SIGBUS %d", crc, ld, steps - s1, asserts, sigbus));
    // запрос «Initialize» от LIM (CLim, 0x08efa6f2…0x08efa72e): [8] = (u16)*(0x098749e8+0x18) — число POI (512 в бинаре);
    // 0x08f07858 кладёт его в CLwtManager+0x8a78, оттуда — CLwtPoiSearchManager::init 0x08f1c88c (0x08f08480)
    long npoi = get32(0x09874a00L) & 0xffff;
    emu.writeMemory(toAddr(0x09d51024L + 0x8a78), new byte[]{(byte) npoi, (byte) (npoi >> 8)});
    where = "openLit"; s1 = steps; long r1 = reads;
    long orc = call(0x08f08408L, limit, 0x09d51024L);
    println(String.format("openLit (0x08f08408): r0=0x%x, шагов %d, чтений LIT %d, проверок %d, SIGBUS %d", orc, steps - s1, reads - r1, asserts, sigbus));
    }
    rc = xrc;
    println("ИТОГ: lit_open статус " + get32(st) + ", CXacDb r0=0x" + Long.toHexString(rc) + ", SIGBUS " + sigbus + ", ошибок кучи " + overflows + ", free " + frees + ", проверок " + asserts);
    for (var e : unknown.entrySet()) println("незнакомая внешняя " + e.getKey() + " ×" + e.getValue());
    emu.dispose();
  }
}
