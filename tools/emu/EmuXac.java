// Эмуляция открытия базы XAC (dbm_opendb.cpp, FUN_08ec684c) на ядре EmuGdb.
// Аргументы: <каталог набора> <вход[:арг…][,вход…] hex> <лимит шагов на вход> [долгота,широта машины]
// Проба: печатает порядок вызванных функций прошивки и незнакомые внешние.
import ghidra.program.model.listing.Function;
import java.util.*;

public class EmuXac extends EmuGdb {
  Map<Long, Integer> seen = new LinkedHashMap<>();
  // DBM — остаток NOBSS ≈ ≤ 23 МиБ (docs/firmware.md, «Пулы памяти»)
  static final Map<Long, long[]> AREAS = Map.of(2L, new long[]{0x40000000L, 23L << 20});
  int logs = 0;
  Map<Long, Integer> sys = new TreeMap<>();
  long[] POS; // X = долгота·72000, Y = широта·111111,1 (docs/formats/xac.md, «Проекция»)

  // Виртуальный диск CDM: каталоги FLDB всех контейнеров набора (pkgdb/*/*.db)
  record Ent(String name, java.io.RandomAccessFile f, long off, long size) {}
  List<Ent> disk = new ArrayList<>();
  List<Ent> found = new ArrayList<>(); int foundAt = 0;
  static final long NAMEBUF = 0x09d22cbcL; // буфер имени найденного файла (FUN_08eb1848)

  void mount(java.io.File set) throws Exception {
    for (java.io.File d : Objects.requireNonNull(new java.io.File(set, "pkgdb").listFiles()))
      if (d.isDirectory()) for (java.io.File f : Objects.requireNonNull(d.listFiles())) {
        var raf = new java.io.RandomAccessFile(f, "r"); byte[] h = new byte[0x24];
        if (raf.length() < 0x220) continue; raf.readFully(h);
        if (!new String(h, 0x14, 4, "latin1").equals("FLDB")) continue;
        long n = le(h, 0x0c);
        for (int i = 0; i < n; i++) {
          byte[] e = new byte[36]; raf.seek(0x220 + 36L * i); raf.readFully(e);
          int z = 8; while (z < 32 && e[z] != 0) z++;
          disk.add(new Ent(new String(e, 8, z - 8, "latin1"), raf, le(e, 0), le(e, 4)));
        }
      }
    println("диск: " + disk.size() + " файлов");
  }
  static long le(byte[] b, int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (long) (b[o + 3] & 0xff) << 24; }
  Ent byName(String path) {
    String n = path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    for (Ent e : disk) if (e.name.equalsIgnoreCase(n)) return e;
    return null;
  }

  void log() throws Exception { // printf без точности: %d %u %x %s %c
    String f = str(arg(1)); StringBuilder o = new StringBuilder(); int ai = 2;
    for (int i = 0; i < f.length(); i++) {
      char c = f.charAt(i);
      if (c != '%' || i + 1 >= f.length()) { o.append(c); continue; }
      int j = i + 1; while (j < f.length() && "0123456789-.lh+ #".indexOf(f.charAt(j)) >= 0) j++;
      if (j >= f.length()) break;
      char t = f.charAt(j); i = j;
      if (t == '%') { o.append('%'); continue; }
      long v = arg(ai++);
      switch (t) {
        case 's': o.append(str(v)); break;
        case 'x': case 'X': case 'p': o.append(Long.toHexString(v)); break;
        case 'u': o.append(v); break;
        case 'c': o.append((char) v); break;
        default: o.append((int) v);
      }
    }
    if (logs++ < 400) println("ЖУРНАЛ " + o.toString().replace("\n", " ").trim());
  }

  @Override
  boolean hook(long pc) throws Exception {
    if (pc == 0x08e82a30L) { // область NOBSS (номер, &начало, &длина): 2 — DBM
      long n = arg(0); long[] ar = AREAS.get(n);
      if (ar == null) { println("область NOBSS " + n + " не задана"); ret(-1); return true; }
      put32(arg(1), ar[0]); put32(arg(2), ar[1]); ret(0); return true; }
    if (pc == 0x08eb1848L) { // поиск файла по маске (маска | 0 — следующий) → имя в NAMEBUF
      long m = arg(0);
      if (m != 0) {
        String rx = "(?i)" + str(m).replace(".", "\\.").replace("*", ".*").replace("?", ".");
        found.clear(); foundAt = 0; for (Ent e : disk) if (e.name.matches(rx)) found.add(e);
        println("поиск " + str(m) + ": " + found.size());
      }
      if (foundAt >= found.size()) { ret(0); return true; }
      byte[] nb = new byte[0x18]; byte[] src = found.get(foundAt++).name.getBytes("latin1");
      System.arraycopy(src, 0, nb, 0, Math.min(src.length, 0x17)); emu.writeMemory(toAddr(NAMEBUF), nb);
      ret(NAMEBUF); return true; }
    if (pc == 0x08eb2454L) { // сведения о файле (путь, вид, info, &размер, &метка)
      String p = str(arg(0)); Ent e = byName(p);
      if (e == null) { println("НЕТ ФАЙЛА " + p); ret(-1); return true; }
      put32(arg(2), disk.indexOf(e) + 1);
      if (arg(3) != 0) put32(arg(3), e.size);
      if (arg(4) != 0) put32(arg(4), 0);
      ret(0); return true; }
    if (pc == 0x08eb1dc0L) { // чтение секторов (имя, info, вид, сектор, секторов, куда)
      long info = arg(1), sec = arg(3), n = arg(4), dest = arg(5);
      if (dest == 0 || n < 1) { ret(0); return true; } // как в прошивке: NULL / нечего грузить
      long id = info == 0 ? 0 : get32(info);
      if (id < 1 || id > disk.size()) { println("ЧТЕНИЕ без файла '" + str(arg(0)) + "' info=" + Long.toHexString(info) + " id=" + id); ret(-1); return true; }
      Ent e = disk.get((int) id - 1); reads++;
      if (dest != 0 && n > 0) {
        byte[] b = new byte[(int) (n << 11)];
        long o = e.off + (sec << 11), have = Math.max(0, Math.min(b.length, e.f.length() - o));
        e.f.seek(o); e.f.readFully(b, 0, (int) have); emu.writeMemory(toAddr(dest), b);
      }
      ret(0); return true; }
    if (pc == 0x080b5420L) { // trapa #255: атомарное сравнение с обменом (адрес r4, ждём r5, ставим r6) → прежнее
      long p = arg(0), want = arg(1), v = get32(p);
      if (v == 0) v = want; // спин-лок 0x01234567 = свободен; конструктор, ставящий его, в эмуляторе не исполнялся
      if (v == want) put32(p, arg(2));
      sys.merge(want << 32 | r("pr"), 1, Integer::sum); ret(v); return true; }
    if (pc == 0x08eabb14L) { // положение машины (&twid, &коорд, …) → биты: 1 twid, 2 координаты
      if (POS == null) { ret(0); return true; }
      put32(arg(1), POS[0]); put32(arg(1) + 4, POS[1]); ret(2); return true; }
    if (pc == 0x08e832b0L) { log(); ret(0); return true; } // журнал нав-ядра (канал, формат, …)
    Function f = getFunctionAt(toAddr(pc));
    if (f != null && !ext.containsKey(pc)) seen.merge(pc, 1, Integer::sum);
    return false;
  }

  @Override
  public void run() throws Exception {
    String[] a = getScriptArgs();
    long limit = a.length > 2 ? Long.parseLong(a[2]) : 50_000_000L;
    for (Function f : currentProgram.getFunctionManager().getFunctions(true)) {
      Function t = f.isThunk() ? f.getThunkedFunction(true) : f;
      if (f.isExternal() || (f.isThunk() && t.isExternal())) ext.put(f.getEntryPoint().getOffset(), t.getName());
    }
    for (Function f : currentProgram.getFunctionManager().getExternalFunctions()) ext.put(f.getEntryPoint().getOffset(), f.getName());
    emu = new ghidra.app.emulator.EmulatorHelper(currentProgram);
    w("r15", STACK);
    put32(0x09a318d4L, LOGOBJ); put32(LOGOBJ, LOGVT);
    for (int i = 0; i < 64; i++) put32(LOGVT + 4L * i, LOGFN + 4L * i);
    mount(new java.io.File(a[0]));
    if (a.length > 3) { String[] q = a[3].split("[,+]"); POS = new long[]{Math.round(Double.parseDouble(q[0]) * 72000), Math.round(Double.parseDouble(q[1]) * 40000000 / 360)}; }
    for (String en : a[1].split("[,+]")) { // вход[:арг:арг…] по очереди, состояние общее
      String[] q = en.split(":"); long[] av = new long[q.length - 1];
      for (int i = 1; i < q.length; i++) av[i - 1] = Long.parseLong(q[i], 16);
      long st = steps, rc = call(Long.parseLong(q[0], 16), limit, av);
      println("вход 0x" + q[0] + ": r0=" + (int) rc + " шагов " + (steps - st) + ", проверок " + asserts);
    }
    int k = 0;
    for (var e : seen.entrySet()) if (k++ < 150) println("  0x" + Long.toHexString(e.getKey()) + " " + getFunctionAt(toAddr(e.getKey())).getName() + " ×" + e.getValue());
    for (var e : sys.entrySet()) println("вызов ядра 0x" + Long.toHexString(e.getKey() >>> 32) + " из 0x" + Long.toHexString(e.getKey() & 0xffffffffL) + " ×" + e.getValue());
    for (var e : unknown.entrySet()) println("незнакомая внешняя " + e.getKey() + " ×" + e.getValue());
    emu.dispose();
  }
}
