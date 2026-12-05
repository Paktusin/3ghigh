// Имена векторов на настоящем коде прошивки: xac_get_names_of_vector (FUN_08274558)
// по каждому блоку набора, после открытия базы фазами DBM (ядро EmuXac/EmuGdb).
// Аргументы: <каталог набора> <первый блок> <последний блок> <шаг> <лимит шагов на вызов> [долгота+широта[/долгота+широта…]]
// Несколько положений через «/»: для каждого — acdbm_prepare_start_fe (тайл у машины в DBM)
// и обход блоков; так один запуск покрывает все тайлы набора.
//
// Зачем: этот путь уронил машину 04.12 — SIGBUS на невыровненной области ссылок
// ZE-NAMEN (docs/boot.md, «Зависание на 13 %»). Ловушка выравнивания SH-4 — в
// EmuGdb.misaligned(). Функция падает на первой же шапке группы, поэтому одного
// вызова на блок хватает, чтобы проверить область ссылок каждого тайла.
//
// Перед обходом — объект CRGXacMap в 0x09cafd0c (на машине — статическая инициализация
// 0x0829c3d0 через синглтон 0x082c2810) и первый вызов главного цикла ZF 0x0829b720
// (слот 12 → xac_acdblib_init 0x0827ce48).
// Три вызова на блок:
//  1) проверка зоны IPD 0x0829bd80(VID, 0, &выход) → слот 32 → u_get_vector_class 0x082731a4 —
//     её делает FUN_0829ce54 при SOZUSTAND_OK (docs/boot.md, «Маршрут не нужен»). С синтетическим
//     VID и без dbm_set_proc_view отказ на всех блоках — обвязка; читатель проверяет EmuSweep;
//  2) путь, которым шла машина 04.12 (стек дампа раскручен по кадрам, docs/boot.md,
//     «Кто вызвал чтение имён»): главный цикл ZF 0x082ba6dc → zf_most_trace_position
//     FUN_082b5690 → FUN_082b5474(запись, VID, -1) → FUN_08edd868 → FUN_08edd7e0 →
//     FUN_08edd398 → names_of_vector(VID, 7, 0x20, …). Вход — сам FUN_082b5474, имя в записи +0x14;
//  3) прямой names_of_vector(VID, 3, 0x20, &число, [стек] имена, виды) — как FUN_08274c50.
//  VID = (номер блока << 16) | (запись << 1); берём запись 1 (VID & 0x7ffe != 0 — условие FUN_082b5474).
public class EmuNames extends EmuXac {
  @Override
  public void run() throws Exception {
    String[] a = getScriptArgs();
    long from = Long.parseLong(a[1]), to = Long.parseLong(a[2]), step = Long.parseLong(a[3]);
    long limit = Long.parseLong(a[4]);
    for (var f : currentProgram.getFunctionManager().getFunctions(true)) {
      var t = f.isThunk() ? f.getThunkedFunction(true) : f;
      if (f.isExternal() || (f.isThunk() && t.isExternal())) ext.put(f.getEntryPoint().getOffset(), t.getName());
    }
    for (var f : currentProgram.getFunctionManager().getExternalFunctions()) ext.put(f.getEntryPoint().getOffset(), f.getName());
    emu = new ghidra.app.emulator.EmulatorHelper(currentProgram);
    w("r15", STACK);
    put32(0x09a318d4L, LOGOBJ); put32(LOGOBJ, LOGVT);
    for (int i = 0; i < 64; i++) put32(LOGVT + 4L * i, LOGFN + 4L * i);
    mount(new java.io.File(a[0]));
    long rc = call(0x08e87b04L, limit);                       // поток нав-ядра
    rc = call(0x08ec684cL, limit);                            // open_database
    println("open_database: r0=" + (int) rc + ", проверок " + asserts);
    if (rc != 0) { println("ИТОГ: база не открылась"); emu.dispose(); return; }
    // Объект CRGXacMap в 0x09cafd0c: на машине его кладёт статическая инициализация
    // 0x0829c3d0(1, 0xffff) через синглтон 0x082c2810; первый вызов главного цикла ZF
    // 0x0829b720 вызывает его слот 12 — xac_acdblib_init 0x0827ce48 (docs/boot.md, «CRGXacMap»).
    where = "CRGXacMap";
    long xm = call(0x082c2810L, limit);
    put32(0x09cafd0cL, xm);
    rc = call(0x0829b720L, limit);
    println(String.format("CRGXacMap: объект 0x%x, xac_acdblib_init 0x%x, SIGBUS %d", xm, get32(0x09a32d68L), sigbus));
    long cnt = alloc(4), names = alloc(0x80), kinds = alloc(0x80), rec = alloc(0x200), ipd = alloc(0x10);
    int ipdOk = 0, ipdFail = 0; StringBuilder ipdFailList = new StringBuilder();
    int zfOk = 0, zfNamed = 0;
    int ok = 0, fail = 0, total = 0, withNames = 0;
    java.util.Map<Integer, Integer> failRc = new java.util.TreeMap<>();
    String[] places = a.length > 5 ? a[5].split("/") : new String[]{""};
    outer:
    for (String pl : places) {
      if (!pl.isEmpty()) { String[] q = pl.split("[,+]"); POS = new long[]{Math.round(Double.parseDouble(q[0]) * 72000), Math.round(Double.parseDouble(q[1]) * 40000000 / 360)}; }
      where = "prepare_start_fe " + pl;
      rc = call(0x08eac1ccL, limit, 0, 1);                   // acdbm_prepare_start_fe «on virgin db»: тайл у машины в DBM
      println("положение " + pl + ": prepare_start_fe r0=" + (int) rc + ", SIGBUS " + sigbus);
      if (rc == -3) break;
      int okHere = 0; StringBuilder okList = new StringBuilder();
      for (long b = from; b <= to; b += step) {
        where = "блок " + b + " (путь ZF)";
        // проверка зоны IPD из FUN_0829ce54 при SOZUSTAND_OK: 0x0829bd80(VID, напр., &выход)
        // → слот 32 CRGXacMap 0x082c2970 (1, если u_get_vector_class 0x082731a4 вернула 0)
        // → 0x0829bd80 возвращает −(слот == 0): 0 — успех, 0xffffffff — отказ u_get_vector_class
        rc = call(0x0829bd80L, limit, (b << 16) | 2, 0, ipd);
        if (rc == -3) { println("SIGBUS на блоке " + b + " (IPD)"); break outer; }
        if (rc == 0) ipdOk++;
        else if (rc == 0xffffffffL) { ipdFail++; ipdFailList.append(' ').append(b); }
        else println("IPD, блок " + b + ": r0=" + (int) rc);
        // сам FUN_082b5474(запись, VID, -1), как из zf_most_trace_position 0x082b5876
        emu.writeMemory(toAddr(rec), new byte[0x200]);
        rc = call(0x082b5474L, limit, rec, (b << 16) | 2, 0xffffffffL);
        if (rc == -3) { println("SIGBUS на блоке " + b + " (путь ZF)"); break outer; }
        if (rc == -1 || rc == -2) println("путь ZF, блок " + b + ": сбой эмуляции " + rc);
        else { zfOk++; if (emu.readMemory(toAddr(rec + 20), 1)[0] != 0) zfNamed++; }
        where = "блок " + b;
        put32(cnt, 0);
        rc = call(0x08274558L, limit, (b << 16) | 2, 3, 0x20, cnt, names, kinds);
        total++;
        if (rc == -3) { println("SIGBUS на блоке " + b); break outer; }
        if (rc == -1 || rc == -2) { println("сбой эмуляции на блоке " + b + ": " + rc); fail++; continue; }
        int n = (short) (get32(cnt) & 0xffff);
        if ((int) rc == 0) { ok++; okHere++; okList.append(' ').append(b); if (n > 0) withNames++; } else { fail++; failRc.merge((int) rc, 1, Integer::sum); }
      }
      println("положение " + pl + ": блоков с ответом " + okHere + ":" + okList);
    }
    println("отказы names_of_vector по коду возврата: " + failRc);
    println(String.format("путь ZF (FUN_082b5474 с CRGXacMap): успешно %d, с названием %d; IPD %d, отказ IPD %d", zfOk, zfNamed, ipdOk, ipdFail));
    if (ipdFail > 0) println("отказ IPD (u_get_vector_class), блоки:" + ipdFailList);
    println(String.format("ИТОГ: вызовов %d, успешно %d (с именами %d), отказ %d, SIGBUS %d, проверок %d, шагов %d",
        total, ok, withNames, fail, sigbus, asserts, steps));
    emu.dispose();
  }
}
