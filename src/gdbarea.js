'use strict';
// Запрос области GDB: сколько контейнеров (тайлов) попадёт в один запрос.
//
// Прошивка: CGGdbController::executeGetContainersInArea (FUN_08c9586c) берёт
// рамку точек запроса и обходит тайлы уровня, пересекающие её; каждый тайл —
// один контейнер в результате. Больше 999 (0x08c95cd8) — отказ «Resulting
// vector is too large», а отказ CGCollector::handleError (0x0925d880)
// перезапрашивает без предела попыток (docs/decisions/gdb.md, CGCollector).
//
// Размер рамки задаёт вид на экране — из кода он не установлен. Поэтому
// считаем для окон S = 2^k единиц уровня верхнюю границу числа тайлов в окне
// S×S в любом положении и сравниваем с заводом наибольшее k, при котором
// граница ≤ 999: завод работает в своих самых плотных местах, значит
// запрашиваемое окно у завода не шире его k; если наше k не меньше — и у нас
// ≤ 999.
//
// Граница: окно S в любом положении лежит в 2×2 выровненных ячейках S×S.
// Тайлы — выровненные листья kd-дерева (стороны 2^lw × 2^lh), не пересекаются;
// тайлов с обеими сторонами ≥ S в окно попадает не больше 4 — их не
// перебираем, а прибавляем 4. Остальные раскладываем по ячейкам.
//
//   node src/gdbarea.js [набор] [--ref maps] [--levels 0-4]

const gm = require('./gdb');
const dataset = require('./dataset');

const LIMIT = 999;
// координаты тайла u16: с k = 16 весь уровень — одна ячейка, дальше то же
const MAX_K = 16;

// все тайлы уровня: { x, y, lw, lh }
function levelTiles(g, h, lv) {
  const gr = gm.levelGrid(g, h, lv);
  if (!gr) return [];
  const offs = new Map();
  for (const e of gr.entries) if (e.sz && e.off >= h.regionEnd) offs.set(e.off, e.sz);
  const out = [];
  for (const [off, sz] of offs) for (const t of gm.cluster(g, h, off, sz).tiles) out.push({ x: t.x, y: t.y, lw: t.lw, lh: t.lh });
  return out;
}

// верхняя граница тайлов в окне S×S (S = 2^k) в любом положении
function windowBound(tiles, k) {
  const cells = new Map();
  const at = (cx, cy) => cells.get(cx * 65536 + cy) || 0;
  for (const t of tiles) {
    if (t.lw >= k && t.lh >= k) continue;              // «большие» — не больше 4 на окно
    const x0 = t.x >> k, x1 = (t.x + (1 << t.lw) - 1) >> k;
    const y0 = t.y >> k, y1 = (t.y + (1 << t.lh) - 1) >> k;
    for (let cx = x0; cx <= x1; cx++) for (let cy = y0; cy <= y1; cy++) cells.set(cx * 65536 + cy, at(cx, cy) + 1);
  }
  // квадраты 2×2, задевающие непустую ячейку: левый верхний угол — сама
  // ячейка или её сосед слева/сверху; каждый считаем один раз
  const seen = new Set();
  let best = 0;
  for (const key of cells.keys()) {
    const cx = Math.floor(key / 65536), cy = key % 65536;
    for (const [qx, qy] of [[cx, cy], [cx - 1, cy], [cx, cy - 1], [cx - 1, cy - 1]]) {
      const q = qx * 65536 + qy;
      if (seen.has(q)) continue;
      seen.add(q);
      best = Math.max(best, at(qx, qy) + at(qx + 1, qy) + at(qx, qy + 1) + at(qx + 1, qy + 1));
    }
  }
  return best + 4;
}

// k → граница, k от минимальной стороны тайла до MAX_K; граница по k
// растёт, поэтому после первого выхода за 999 дальше не считаем
function levelProfile(tiles) {
  if (!tiles.length) return [];
  const rows = [];
  for (let k = tiles.reduce((m, t) => Math.min(m, t.lw, t.lh), 99); k <= MAX_K; k++) {
    const bound = windowBound(tiles, k);
    rows.push({ k, bound });
    if (bound > LIMIT) break;
  }
  return rows;
}

// наибольшее k, при котором граница ≤ 999 (Infinity — весь уровень ≤ 999)
function maxSafeK(rows) {
  let k = -Infinity;
  for (const r of rows) { if (r.bound > LIMIT) return k; k = r.k; }
  return Infinity;
}

// профиль уровней уже открытого тома
function profile(g, h, levels) {
  const res = {};
  for (const i of levels) {
    if (!h.levels[i]) continue;
    const tiles = levelTiles(g, h, h.levels[i]);
    res[i] = { tiles: tiles.length, rows: levelProfile(tiles) };
  }
  return res;
}

module.exports = { LIMIT, levelProfile, maxSafeK, profile };

if (require.main === module) {
  const args = process.argv.slice(2);
  const opt = (k) => { const i = args.indexOf(k); return i >= 0 ? args[i + 1] : null; };
  const pos = args.filter((a, j) => !a.startsWith('--') && !(j > 0 && args[j - 1].startsWith('--')));
  const [a, b] = (opt('--levels') || '0-11').split('-').map(Number);
  const levels = []; for (let i = a; i <= (b === undefined ? a : b); i++) levels.push(i);
  const open = (root) => { const g = gm.openGdb(root); return profile(g, gm.header(g), levels); };
  const our = open(dataset.resolveRoot(pos[0] || 'out/cyprus'));
  const ref = opt('--ref') ? open(opt('--ref')) : null;
  const pw = (k) => (k === Infinity ? 'весь уровень' : '2^' + k);
  let bad = 0;
  for (const i of levels) {
    if (!our[i]) continue;
    const ko = maxSafeK(our[i].rows), kf = ref && ref[i] ? maxSafeK(ref[i].rows) : null;
    console.log('L' + i + ': тайлов ' + our[i].tiles + (kf !== null ? ', у завода ' + ref[i].tiles : '') +
                '; окно с ≤ ' + LIMIT + ': у нас ' + pw(ko) + (kf !== null ? ', у завода ' + pw(kf) : ''));
    for (const r of our[i].rows) console.log('  окно 2^' + r.k + ': у нас ≤ ' + r.bound);
    if (kf !== null && ko < kf) bad++;
  }
  if (ref) {
    console.log(bad ? 'окно уже заводского на уровнях: ' + bad : 'запрос области: окно нигде не уже заводского');
    process.exitCode = bad ? 1 : 0;
  }
}
