// Эмуляция открытия LIT и CXacDb из состояния NDL FUN_08236158 (ядро EmuXac/EmuGdb).
// Аргументы: <каталог набора> <лимит шагов на вход>
// LIT — логический файл из записей FLDB pkgdb/LIT*/*.db по порядку томов (у завода
// .LIT+.LI2+.LI3+.LI4, сквозные смещения), чтение — FUN_08cc468c.
import java.io.RandomAccessFile;
import java.util.*;

public class EmuLit extends EmuXac {
  static final long FLIT = 0x5f400000L, FVT = 0x5f400100L, FFN = 0x5f500000L; // объект файла LIT
  static final long FXAC = 0x5f410000L; // объект «каталог XAC»: метод +8 — имя базы
  List<Ent> lit = new ArrayList<>(); long litLen = 0;
  String own = ""; int named = 0;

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
      if (f != FLIT) { println("чтение 0x08cc468c чужого файла 0x" + Long.toHexString(f)); ret(0); return true; }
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
    Ent e = byName(n);
    if (named <= 60) println("  по имени: имя@0x" + Long.toHexString(name) + " '" + str(name) + "' → " + n + " off=" + off + " size=" + size);
    if (e == null || size <= 0 || size > 64 << 20 || off < 0 || off + size > e.size()) { println("  не прочитано: '" + n + "' off=" + off + " size=" + size); ret(0); return true; }
    byte[] b = new byte[(int) size]; e.f().seek(e.off() + off); e.f().readFully(b, 0, (int) Math.min(size, e.size() - off));
    emu.writeMemory(toAddr(dest), b); reads++; ret(1); return true;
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
    call(0x08e87b04L, limit); // поток нав-ядра
    long st = alloc(16);
    long rc = call(0x08cc4f58L, limit, 0x09bde22cL, FLIT, st, 0, litLen & 0xffffffffL, litLen >>> 32); // длина файла LIT (u64 на стеке, r7 пуст; в системе — 0x09425d54)
    println("lit_open: r0=0x" + Long.toHexString(rc) + " статус " + get32(st) + ", шагов " + steps + ", проверок " + asserts + ", чтений " + reads);
    long st0 = steps;
    rc = call(0x08cf4014L, limit, FLIT, FXAC);
    println("CXacDb (0x08cf4014): r0=0x" + Long.toHexString(rc) + ", шагов " + (steps - st0) + ", проверок " + asserts);
    println("ИТОГ: lit_open статус " + get32(st) + ", CXacDb r0=0x" + Long.toHexString(rc) + ", SIGBUS " + sigbus + ", проверок " + asserts);
    for (var e : unknown.entrySet()) println("незнакомая внешняя " + e.getKey() + " ×" + e.getValue());
    emu.dispose();
  }
}
