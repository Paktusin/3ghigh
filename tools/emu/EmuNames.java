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
// Вызов — как у прошивки (FUN_08274c50, 0x08274cbe):
//   names_of_vector(VID, 3, 0x20, &число, [стек] имена[0x20], виды[0x20]),
//   VID = (номер блока << 16) | (запись << 1); берём запись 1.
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
    long cnt = alloc(4), names = alloc(0x80), kinds = alloc(0x80);
    int ok = 0, fail = 0, total = 0, withNames = 0;
    String[] places = a.length > 5 ? a[5].split("/") : new String[]{""};
    outer:
    for (String pl : places) {
      if (!pl.isEmpty()) { String[] q = pl.split("[,+]"); POS = new long[]{Math.round(Double.parseDouble(q[0]) * 72000), Math.round(Double.parseDouble(q[1]) * 40000000 / 360)}; }
      where = "prepare_start_fe " + pl;
      rc = call(0x08eac1ccL, limit, 0, 1);                   // acdbm_prepare_start_fe «on virgin db»: тайл у машины в DBM
      println("положение " + pl + ": prepare_start_fe r0=" + (int) rc + ", SIGBUS " + sigbus);
      if (rc == -3) break;
      int okHere = 0;
      for (long b = from; b <= to; b += step) {
        where = "блок " + b;
        put32(cnt, 0);
        rc = call(0x08274558L, limit, (b << 16) | 2, 3, 0x20, cnt, names, kinds);
        total++;
        if (rc == -3) { println("SIGBUS на блоке " + b); break outer; }
        if (rc == -1 || rc == -2) { println("сбой эмуляции на блоке " + b + ": " + rc); fail++; continue; }
        int n = (short) (get32(cnt) & 0xffff);
        if ((int) rc == 0) { ok++; okHere++; if (n > 0) withNames++; } else fail++;
      }
      println("положение " + pl + ": блоков с ответом " + okHere);
    }
    println(String.format("ИТОГ: вызовов %d, успешно %d (с именами %d), отказ %d, SIGBUS %d, проверок %d, шагов %d",
        total, ok, withNames, fail, sigbus, asserts, steps));
    emu.dispose();
  }
}
