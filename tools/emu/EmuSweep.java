// Обход API чтения XAC прошивки по векторам набора — под ловушкой выравнивания SH-4
// (EmuGdb.misaligned). Ошибка формата, которая на машине дала бы SIGBUS, видна без установки.
//
// Аргументы: <каталог набора> <лимит шагов на вызов> <долгота+широта[/…]> <векторов на блок>
//            <предел get_nextvect на окно> [имён (NID) всего, 0 — все] [вид процесса DBM, 2] [блоков всего, 0 — все]
//
// Порядок (как EmuNames): open_database 0x08ec684c, объект CRGXacMap и первый проход
// главного цикла ZF 0x0829b720 (слот 12 → xac_acdblib_init 0x0827ce48), вид процесса DBM 2
// (dbm_set_proc_view 0x08ead2d4, как KDV 0x08ece7fe). Для каждого положения —
// acdbm_prepare_start_fe 0x08eac1cc(0,1) (тайл у машины в DBM), затем по каждому видимому блоку
// DBM векторы спрашиваются у самой прошивки: get_firstvect_inarea 0x08272044(итератор, сведения,
// &мин, &макс) + get_nextvect 0x08271dbc(итератор, сведения) по окну внутри рамки блока; VID — в
// сведениях +0xc (как читает FUN_08ed8f84: 0x08ed9008). Первые <M> векторов блока проходят все
// читатели ниже; имена (NID) — из names_of_vector, каждый NID — один раз.
//
// Расход (out/cyprus-al): names_of_vector гр. 3/7 и get_showname ≈ 91 тыс. шагов на вызов,
// остальные 0,5–7 тыс.; ≈ 0,4 млн шагов на вектор.
//
// Сигнатуры (после «—» адрес вызывающего или обёртки CRGXacMap, по которому взяты аргументы):
//   get_vectinfo   0x082731a4 / 0x082731d4 (VID, напр. 0|1, &сведения) = 0x082730b8(…, 0|8)   — обёртка 0x082c2970/0x082c2998
//   scan_far_vecttree 0x082700f0 / 0x08270110 (VID, напр., &дерево)                            — 0x082c29c0, SOT 0x08f42952
//   vtre_get 0x0827076c (дерево, i ∈ −1…n−1, &узел); n — short дерево+0x44                       — 0x082c2a10, 0x08243c6a
//   vtre_expand 0x08270710 (узел, &дерево2, уровень = узел+0x1c & 7, 7)                         — 0x08227130
//   names_of_vector 0x08274558 (VID, группа 2|3|7, 0x20, &число:short, NID[32], виды[32])      — 0x082c2bd0, 0x08edd922 (2), 0x08ed90cc (3), 0x08edd47c (7)
//   get_showname_of_vector 0x08274c50 (VID, 0, 0x3ffff, &NID) и 0x0827539c (VID, &NID)        — 0x082c2ab8, 0x0827539c
//   get_nameinfo 0x082799ec (NID, &сведения)                                                    — 0x082c2a58, 0x08ece062
//   get_nametyp 0x0827a0f0 (NID, &тип)                                                          — 0x082c2a78
//   xac_get_name 0x08279acc (NID, буфер, 224) и 0x08279de8 (NID, буфер) = то же с 224          — 0x082c2ae0, SO 0x08ede3a0
//   get_name_language 0x08279f2c (NID, &язык:u32)                                               — SO 0x08ede3f4
//   get_higher_area_name 0x0827a864 (NID, &NID области)                                         — 0x082c2d48
//   get_first_hnr_of_nid 0x08f49f9c (итератор, NID) → get_first_hnr_vector 0x08f4a6c8 (итератор, &VID) — kdv 0x08ed5190/0x08ed51c6
//   xac_get_fe_gruppe 0x0827e02c (номер FE) — по номерам FE из журнала «load_layer: fe N»       — 0x082c2d30
//   u_get_koord_c 0x08272798 (&маска) / 0x0827275c (маска уровней) — перед перебором, как 0x08ed8fc4…0x08ed903e
import java.util.*;

public class EmuSweep extends EmuXac {
  static class St { long calls, ok, sig, steps; Map<Long, Integer> rc = new TreeMap<>(); String pc; }
  Map<String, St> stat = new LinkedHashMap<>();
  Set<Long> fes = new TreeSet<>();
  int sigPrinted = 0;
  long limit;

  @Override
  public void println(String s) {
    if (s.startsWith("ЖУРНАЛ") && s.contains("load_layer: fe ")) {
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("load_layer: fe (\\d+)").matcher(s);
      if (m.find()) fes.add(Long.parseLong(m.group(1)));
    }
    if (s.startsWith("SIGBUS") && sigPrinted++ >= 30) return; // первые 30, дальше — счёт в таблице
    super.println(s);
  }

  // Сообщения библиотеки XAC «XAC: check…», «XAC: error…»: 0x08e830f0(формат, …) — формат в r4
  // (КОД: 0x082730d8… передаёт «XAC: check<0 bei get_vectinfo(VID=%08lx, Dir=%d)» первым аргументом).
  // Подмена: печать вместо настоящего вывода (тот через vsnprintf, в обвязке не исполняется).
  Map<String, Integer> xacMsg = new TreeMap<>();
  List<Long> held = new ArrayList<>();
  boolean broken = false; // после SIGBUS вызов упёрся в лимит шагов — состояние испорчено, обход прекращается
  @Override
  boolean hook(long pc) throws Exception {
    if (pc == 0x08e830f0L) {
      String f = str(arg(0)); StringBuilder o = new StringBuilder(); int ai = 1;
      for (int i = 0; i < f.length(); i++) {
        char c = f.charAt(i);
        if (c != '%' || i + 1 >= f.length()) { o.append(c); continue; }
        int j = i + 1; while (j < f.length() && "0123456789-.lh+ #".indexOf(f.charAt(j)) >= 0) j++;
        if (j >= f.length()) break;
        char t = f.charAt(j); i = j;
        if (t == '%') { o.append('%'); continue; }
        long v = arg(ai++);
        if (t == 's') o.append(str(v)); else if (t == 'x' || t == 'X') o.append(Long.toHexString(v)); else o.append((int) v);
      }
      String m = o.toString().replace('\n', ' ').trim();
      String key = (where.split(" ")[0] + " | " + f.trim());
      if (xacMsg.merge(key, 1, Integer::sum) <= 3) println("XAC-СООБЩЕНИЕ " + where + ": " + m);
      ret(0); return true;
    }
    // замки библиотеки XAC: взятие 0x08235d80(замок), отдача 0x08235cfc(замок, строка) — пары в каждом
    // читателе (КОД: get_nextvect 0x08271e98 / 0x08271eb0). Учёт — чтобы после SIGBUS отдать взятые.
    if (pc == 0x08235d80L) held.add(arg(0));
    else if (pc == 0x08235cfcL) held.remove(arg(0));
    return super.hook(pc);
  }

  // Вызов читателя: учёт кода возврата; после SIGBUS — восстановить стек.
  long rd(String name, long fn, long... a) throws Exception {
    St s = stat.computeIfAbsent(name, k -> new St());
    long sp = r("r15"); int sb = sigbus;
    String w0 = where; where = name + " " + w0;
    long st0 = steps;
    long rc = call(fn, limit, a);
    s.steps += steps - st0;
    where = w0;
    s.calls++;
    if (sigbus != sb) {
      s.sig++; if (s.pc == null) s.pc = sigbusAt.replaceAll(".*(pc=0x[0-9a-f]+).*(\\(pr=0x[0-9a-f]+\\)).*", "$1 $2");
      w("r15", sp);
      // Восстановление обвязки (не код прошивки): на машине процесс бы упал. Чтобы обход шёл дальше,
      // отдать замки XAC, взятые прерванным читателем, в обратном порядке.
      List<Long> h = new ArrayList<>(held); held.clear(); Collections.reverse(h);
      for (long lk : h) call(0x08235cfcL, limit, lk, 0);
      w("r15", sp); return -3;
    }
    if (rc == -2 && sigbus > 0) { broken = true; println("ОБХОД ПРЕКРАЩЁН: после SIGBUS " + name + " упёрся в лимит шагов"); }
    if (rc == -1 || rc == -2) { w("r15", sp); s.rc.merge(rc == -1 ? -1000L : -2000L, 1, Integer::sum); return rc; } // сбой эмуляции / лимит шагов
    long v = (int) rc;
    if (v == 0) s.ok++; else s.rc.merge(v, 1, Integer::sum);
    return v;
  }

  @Override
  public void run() throws Exception {
    String[] a = getScriptArgs();
    limit = Long.parseLong(a[1]);
    String[] places = a[2].split("/");
    int perBlock = Integer.parseInt(a[3]);   // векторов на блок
    int maxCalls = Integer.parseInt(a[4]);   // предел get_nextvect на окно
    int maxNid = a.length > 5 ? Integer.parseInt(a[5]) : 0;
    int maxBlk = a.length > 7 ? Integer.parseInt(a[7]) : 0; // блоков всего (0 — все): для заводского набора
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
    long t0 = System.currentTimeMillis();
    long rc = call(0x08e87b04L, 1_000_000_000L);                // поток нав-ядра
    rc = call(0x08ec684cL, 1_000_000_000L);  // завод: > 50 млн шагов                     // open_database
    println("open_database: r0=" + (int) rc + ", проверок " + asserts);
    if (rc != 0) { println("ИТОГ: база не открылась"); emu.dispose(); return; }
    where = "CRGXacMap";
    long xm = call(0x082c2810L, limit);
    put32(0x09cafd0cL, xm);
    call(0x0829b720L, limit);                                // слот 12 → xac_acdblib_init
    println(String.format("CRGXacMap: объект 0x%x, xac_acdblib_init 0x%x", xm, get32(0x09a32d68L)));
    // Вид процесса DBM (dbm_set_proc_view 0x08ead2d4 → состояние библиотеки XAC +0x5cdc). Блок
    // виден, только если (вид блока & вид процесса) ≠ 0 (0x08ea3e74 → 0x08ead3c4); без этого
    // блок 0x08eb3bb0 = 0, и перебор по окну и get_vectinfo ничего не находят. Задача на машине
    // ставит вид сама; здесь — 2, как KDV перед чтением XAC: 0x08ece7fe → 0x08eac424 (mov #2,r4).
    where = "вид процесса";
    long view = a.length > 6 ? Long.parseLong(a[6]) : 2;
    call(0x08ead2d4L, limit, view);

    long it = alloc(0x100), vi = alloc(0x100), mn = alloc(8), mx = alloc(8);
    long vi2 = alloc(0x100), tree = alloc(0x1000), node = alloc(0x100), tree2 = alloc(0x1000);
    long cnt = alloc(4), nids = alloc(0x80), kinds = alloc(0x80), out = alloc(0x10);
    long info = alloc(0x200), buf = alloc(0x100), hit = alloc(0x1000);
    // u_get_koord_c: маска уровней XAC в состоянии библиотеки +4 (0x0827275c; требует mode & 0x1e ≠ 0).
    // Перебор по окну смотрит только уровни из маски (0x08270ec8: (байт +4 >> уровень) & 1).
    // Как FUN_08ed8f84: прочитать 0x08272798, поставить 2 (уровень 1) на время перебора, вернуть (0x08ed8fc4…0x08ed903e).
    where = "koord";
    rd("u_get_koord_c get 0x08272798", 0x08272798L, out);
    long mode0 = get32(out) & 0xff;

    Set<Long> seenVid = new HashSet<>(), seenNid = new LinkedHashSet<>();
    int vecTotal = 0, vecDone = 0, noVec = 0; Set<Long> doneBlk = new HashSet<>();
    for (String pl : places) {
      String[] q = pl.split("[,+]");
      double lon = Double.parseDouble(q[0]), lat = Double.parseDouble(q[1]);
      POS = new long[]{Math.round(lon * 72000), Math.round(lat * 40000000 / 360)};
      where = "prepare_start_fe " + pl;
      rc = call(0x08eac1ccL, 50_000_000L, 0, 1);
      println("положение " + pl + ": prepare_start_fe r0=" + (int) rc + ", SIGBUS " + sigbus);
      if (rc == -2 && sigbus > 0) { broken = true; println("ОБХОД ПРЕКРАЩЁН: после SIGBUS prepare_start_fe упёрся в лимит шагов"); }
      if (broken) break;
      // Блоки DBM: таблица *0x09a5beac по 8 б (указатель, вид u16), число — u16 *(*0x09a5beb0 + 0x9e)
      // (КОД: 0x08ea3e74/0x08ea3da8, слова 0x08ea3eb8…0x08ea3ec4). Рамка блока — 4×i32 BE с +0x18,
      // уровень — байт +0x39 (КОД: 0x0827134c, случай 3). Для каждого видимого блока (указатель ≠ 0,
      // вид & вид процесса) — окно у центра рамки (±1/8, затем вся рамка), маска уровней по +0x39,
      // перебор get_firstvect_inarea/get_nextvect, берутся первые <M> векторов этого блока.
      long tb = get32(0x09a5beacL), nb = get32(get32(0x09a5beb0L) + 0x9e) & 0xffff;
      List<long[]> vids = new ArrayList<>();
      int here = 0, blocks = 0;
      for (long b = 0; b < nb && !broken; b++) {
        long bp = get32(tb + 8 * b), bv = get32(tb + 8 * b + 4) & 0xffff;
        if (bp == 0 || (bv & view) == 0 || doneBlk.contains(b)) continue;
        if (maxBlk > 0 && doneBlk.size() >= maxBlk) break;
        doneBlk.add(b); blocks++;
        byte[] h = emu.readMemory(toAddr(bp), 0x40);
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(h);
        long x0 = bb.getInt(0x18), y0 = bb.getInt(0x1c), x1 = bb.getInt(0x20), y1 = bb.getInt(0x24);
        long lay = 1L << (((((h[0x39] >> 1) & 3) - 1) & 3) + 1); // как 0x0827134c: ((b>>1&3)-1)&3 → бит маски +1
        int got = 0;
        for (int pass = 0; pass < 2 && got == 0; pass++) {
          long cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, dx = pass == 0 ? Math.max(1, (x1 - x0) / 8) : (x1 - x0) / 2 + 1, dy = pass == 0 ? Math.max(1, (y1 - y0) / 8) : (y1 - y0) / 2 + 1;
          put32(mn, cx - dx); put32(mn + 4, cy - dy); put32(mx, cx + dx); put32(mx + 4, cy + dy);
          where = "перечень блок " + b;
          emu.writeMemory(toAddr(it), new byte[0x100]);
          rd("u_get_koord_c set 0x0827275c", 0x0827275cL, lay);
          long r0 = rd("get_firstvect_inarea 0x08272044", 0x08272044L, it, vi, mn, mx);
          for (int n = 0; r0 == 0 && n < maxCalls; n++) {
            long vid = get32(vi + 0xc) & 0xffff7ffeL; int dir = emu.readMemory(toAddr(vi + 0x42), 1)[0];
            here++;
            if ((vid >>> 16) == b && seenVid.add(vid)) { vids.add(new long[]{vid, dir & 1}); if (++got >= perBlock) break; }
            r0 = rd("get_nextvect 0x08271dbc", 0x08271dbcL, it, vi);
          }
          if (mode0 != 0) rd("u_get_koord_c set 0x0827275c", 0x0827275cL, mode0);
        }
        if (got == 0) { noVec++; println(String.format("блок %d (уровень-маска %d, рамка %d %d %d %d): векторов не найдено", b, lay, x0, y0, x1, y1)); }
      }
      vecTotal += here;
      println("положение " + pl + ": блоков в DBM " + nb + ", новых видимых " + blocks + ", векторов перебрано " + here + ", в выборке " + vids.size());

      for (long[] v : vids) {
        if (broken) break;
        long vid = v[0], dir = v[1];
        where = String.format("VID %08x", vid);
        vecDone++;
        rd("get_vectinfo 0x082731a4", 0x082731a4L, vid, dir, vi2);
        rd("get_vectinfo/8 0x082731d4", 0x082731d4L, vid, dir, vi2);
        for (long fn : new long[]{0x082700f0L, 0x08270110L}) {
          emu.writeMemory(toAddr(tree), new byte[0x400]);
          String nm = fn == 0x082700f0L ? "scan_far_vecttree 0x082700f0" : "scan_far_vecttree/8 0x08270110";
          if (rd(nm, fn, vid, dir, tree) != 0) continue;
          int n = (short) (get32(tree + 0x44) & 0xffff);
          for (int i = -1; i < Math.min(n, 4); i++) {
            if (rd("vtre_get 0x0827076c", 0x0827076cL, tree, i & 0xffffffffL, node) != 0) continue;
            if (i <= 0 && fn == 0x082700f0L) {
              emu.writeMemory(toAddr(tree2), new byte[0x400]);
              rd("vtre_expand 0x08270710", 0x08270710L, node, tree2, get32(node + 0x1c) & 7, 7);
            }
          }
        }
        for (int g : new int[]{2, 3, 7}) {
          put32(cnt, 0);
          if (rd("names_of_vector гр." + g + " 0x08274558", 0x08274558L, vid, g, 0x20, cnt, nids, kinds) != 0) continue;
          int n = Math.min(0x20, Math.max(0, (short) (get32(cnt) & 0xffff)));
          for (int i = 0; i < n; i++) { long nid = get32(nids + 4L * i); if (maxNid == 0 || seenNid.size() < maxNid) seenNid.add(nid); }
        }
        rd("get_showname_of_vector 0x08274c50", 0x08274c50L, vid, 0, 0x3ffff, out);
        rd("showname 0x0827539c", 0x0827539cL, vid, out);
      }
    }
    // Читатели по имени (NID): каждый NID один раз
    int hnrVec = 0;
    for (long nid : seenNid) {
      if (broken) break;
      where = String.format("NID %08x", nid);
      rd("get_nameinfo 0x082799ec", 0x082799ecL, nid, info);
      rd("get_nametyp 0x0827a0f0", 0x0827a0f0L, nid, out);
      rd("xac_get_name 0x08279acc", 0x08279accL, nid, buf, 224);
      rd("xac_get_name/224 0x08279de8", 0x08279de8L, nid, buf);
      rd("get_name_language 0x08279f2c", 0x08279f2cL, nid, out);
      rd("get_higher_area_name 0x0827a864", 0x0827a864L, nid, out);
      emu.writeMemory(toAddr(hit), new byte[0x200]);
      if (rd("get_first_hnr_of_nid 0x08f49f9c", 0x08f49f9cL, hit, nid) == 0) {
        put32(out, 0);
        if (rd("get_first_hnr_vector 0x08f4a6c8", 0x08f4a6c8L, hit, out) == 0) {
          long hv = get32(out); hnrVec++;
          rd("get_vectinfo (VID номера дома) 0x082731a4", 0x082731a4L, hv & 0xffff7ffeL, hv & 1, vi2);
        }
      }
    }
    where = "FE";
    for (long fe : fes) rd("xac_get_fe_gruppe 0x0827e02c", 0x0827e02cL, fe);

    println(String.format("векторов в окнах %d, проверено %d, NID %d, векторов номеров домов %d, FE %s",
        vecTotal, vecDone, seenNid.size(), hnrVec, fes));
    println("ТАБЛИЦА читатель | вызовов | 0 | прочие коды | SIGBUS | шагов на вызов");
    for (var e : stat.entrySet()) {
      St s = e.getValue();
      StringBuilder o = new StringBuilder();
      for (var r : s.rc.entrySet()) o.append(r.getKey() == -1000 ? "сбой эмуляции" : r.getKey() == -2000 ? "лимит" : String.valueOf(r.getKey())).append("×").append(r.getValue()).append(' ');
      println(String.format("ЧИТАТЕЛЬ %s | %d | %d | %s| %d%s | %d", e.getKey(), s.calls, s.ok, o, s.sig, s.pc == null ? "" : " " + s.pc, s.calls == 0 ? 0 : s.steps / s.calls));
    }
    for (var e : xacMsg.entrySet()) println("XAC-СООБЩЕНИЙ " + e.getKey().replace('\n', ' ') + " ×" + e.getValue());
    for (var e : unknown.entrySet()) println("незнакомая внешняя " + e.getKey() + " ×" + e.getValue());
    println(String.format("ИТОГ: векторов %d, NID %d, SIGBUS %d, проверок %d, шагов %d, %d с",
        vecDone, seenNid.size(), sigbus, asserts, steps, (System.currentTimeMillis() - t0) / 1000));
    emu.dispose();
  }
}
