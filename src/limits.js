'use strict';
// Сверка собранного набора с пределами памяти прошивки — таблица «Пределы
// памяти» в CLAUDE.md. Заводские максимумы — константы оттуда (не пересчёт по
// maps/), «у нас» — замер по набору штатными читателями.
//
//   node src/limits.js [out/cyprus]
//
// Выход за заводской максимум — код 1.

const fs = require('fs');
const path = require('path');
const fldb = require('./fldb');
const xac = require('./xac');
const xg = require('./xacgraph');
const gm = require('./gdb');
const ga = require('./gdbarea');
const GF = require('./gdbfactory');
const KS = require('./litkeys');
const litpoi = require('./litpoi');
const D = require('./litdict');
const { findContainer } = require('./setcheck');

const rows = [];
// строка таблицы: max — заводской максимум (null — не замерено), our — наш замер
// (число или готовый текст); over — свой вердикт, по умолчанию our > max
const row = (part, fac, max, our, note, over = max === null ? null : our > max) =>
  rows.push({ part, fac, our, note, over });
const fmt = (n) => (typeof n === 'string' ? n : String(n)).replace(/\B(?=(\d{3})+(?!\d))/g, ' ');
const med = (a) => { const s = [...a].sort((x, y) => x - y); return s[s.length >> 1]; };
const top = (a) => a.reduce((m, v) => Math.max(m, v), 0);

// ---- XAC: тайлы, блоки, под-блоки, файлы уровней
function xacRows(root) {
  const c = findContainer(root);
  const t = { nodes: [], vec: [], blocks: [], area: [], file: [], bNodes: [], sub: [], subW: [], subH: [] };
  for (const e of c.ents.filter((x) => /_1\.xac$/.test(x.name))) {
    const buf = fldb.read(c.db, e);
    const S = xac.sections(buf).list.filter((x) => x.name === 'VEKTORBLOCK');
    const blocks = S.map((x) => buf.subarray(x.offset, x.offset + x.total));
    let nodes = 0;
    for (const b of blocks) {
      const n = xg.graphOf(b).nodes.length;
      nodes += n; t.bNodes.push(n);
      // цепочка заголовков под-блоков (22 б): первый — за шапкой блока,
      // +0x00 0xc000|n, +0x02 до следующего (0 — последний), +0x04 рамка
      for (let p = b.readUInt16BE(0x40), k = 0; k < 4096 && (b.readUInt16BE(p) & 0xc000) === 0xc000; k++) {
        t.sub.push(b[p + 1]);
        t.subW.push(b.readInt32BE(p + 12) - b.readInt32BE(p + 4));
        t.subH.push(b.readInt32BE(p + 16) - b.readInt32BE(p + 8));
        const d = b.readUInt16BE(p + 2);
        if (!d) break;
        p += d;
      }
    }
    t.nodes.push(nodes);
    t.vec.push(xg.tileEdges(blocks).edges.size);
    t.blocks.push(S.length);
    t.area.push(S[S.length - 1].offset + S[S.length - 1].total - S[0].offset);
    t.file.push(e.size);
  }
  const size = (re) => top(c.ents.filter((x) => re.test(x.name)).map((x) => x.size));
  const n = t.nodes.length;
  row('XAC: узлов на тайл', '111 540 (AB05)', 111540, top(t.nodes), n + ' тайла');
  row('XAC: векторов на тайл', '125 235 (SP4U)', 125235, top(t.vec));
  row('XAC: блоков на тайл', '19', 19, top(t.blocks));
  row('XAC: область блоков тайла, б', '2,0 МБ', 2000000, top(t.area));
  row('XAC: файл тайла `_1.xac`, б', '4,7 МБ', 4700000, top(t.file));
  row('XAC: файл уровня 2 `_2.xac`, б', '188 924', 188924, size(/_2\.xac$/));
  row('XAC: `_N_3.b`, б', '3,27 МБ', 3270000, size(/_\d+_3\.b$/));
  row('XAC: `_N_3.v`, б', '1,69 МБ', 1690000, size(/_\d+_3\.v$/));
  row('XAC: `_N_4.b`, б', '2 048 044', 2048044, size(/_\d+_4\.b$/));
  row('XAC: `_N_4.v`, б', '986 392', 986392, size(/_\d+_4\.v$/));
  row('XAC: узлов в блоке', '9 962', 9962, top(t.bNodes));
  row('XAC: узлов в под-блоке', '150, медиана 37, рамка ~1000×1000', 150, top(t.sub),
      'медиана ' + med(t.sub) + ', рамка ' + med(t.subW) + '×' + med(t.subH) + ', под-блоков ' + fmt(t.sub.length));
}

// ---- GDB: кластеры, тайлы, элементы, точки, таблицы ссылок XAC → GDB
function gdbRows(root) {
  const dir = path.join(root, 'pkgdb', 'GDB');
  const buf = fs.readFileSync(path.join(dir, fs.readdirSync(dir).find((x) => /\.gdb$/i.test(x))));
  const g = gm.openBuffer(buf, null), h = gm.header(g);
  const L = h.levels.map((lv) => {
    const r = { perCluster: 0, els: 0, size: 0, pts: 0, s2: 0, poly: [], tiles: [] };
    const gr = gm.levelGrid(g, h, lv);
    if (!gr) return r;
    const offs = new Map();
    for (const e of gr.entries) if (e.sz && e.off >= h.regionEnd) offs.set(e.off, e.sz);
    for (const [off, sz] of offs) {
      const cl = gm.cluster(g, h, off, sz);
      r.perCluster = Math.max(r.perCluster, cl.tiles.length);
      for (const t of cl.tiles) {
        r.tiles.push({ x: t.x, y: t.y, lw: t.lw, lh: t.lh });   // для запроса области
        if (!t.size) continue;
        r.size = Math.max(r.size, t.size);
        const blob = gm.read(g, t.off, t.size);
        r.s2 = Math.max(r.s2, gm.s2Of(blob));
        // байт +9 записи тайла — ширина координаты, +10 — прямой путь точек
        const els = gm.readElements(blob, { W: t.attr, simple: t.b10 === 1 }).els;
        r.els = Math.max(r.els, els.length);
        r.pts = Math.max(r.pts, els.reduce((s, e) => s + e.n, 0));
        for (const e of els) if (e.type === 0 && e.cls !== 16) r.poly.push(e.n);   // 16 — рамка тайла
      }
    }
    return r;
  });
  // заводские максимумы по всем 12 уровням — src/gdbfactory.js (их же берёт генератор)
  const lvs = L.map((_, i) => i);
  for (const i of lvs) row('GDB: тайлов на кластер L' + i, fmt(GF.PER_CLUSTER[i]), GF.PER_CLUSTER[i], L[i].perCluster);
  for (const i of lvs) row('GDB: элементов в тайле L' + i, fmt(GF.ELS[i]), GF.ELS[i], L[i].els);
  for (const i of lvs) row('GDB: сырые строки S2 в тайле L' + i + ', б', fmt(GF.S2[i]), GF.S2[i], L[i].s2);
  row('GDB: точек в многоугольнике', '1 764 (этим счётом)', 1764, top(L.map((x) => top(x.poly))),
      'медиана L0 ' + med(L[0].poly) + ', L1 ' + med(L[1].poly));
  [59816, 37812, 38106, 38513].forEach((m, i) => row('GDB: тайл L' + i + ', б', fmt(m) + ' (u16 — 64 КБ)', m, L[i].size));
  [27714, 11421, 11096].forEach((m, i) => row('GDB: точек в тайле L' + i, fmt(m), m, L[i].pts));
  // запрос области (FUN_08c9586c): > 999 тайлов в рамке — отказ и вечный
  // перезапрос. Площадь рамки из кода не установлена, поэтому сравнение по
  // окнам 2^k (src/gdbarea.js): наибольшее окно, в котором в любом положении
  // ≤ 999 тайлов, у нас должно быть не меньше заводского (GF.AREA_K).
  const pw = (k) => (k === Infinity ? 'весь уровень' : '2^' + k);
  for (const i of lvs) {
    const k = ga.maxSafeK(ga.levelProfile(L[i].tiles)), f = GF.AREA_K[i];
    row('GDB: запрос области L' + i + ', окно с ≤ ' + ga.LIMIT + ' тайлов', pw(f) + ' (`0x08c95cd8`)', null, pw(k),
        'тайлов ' + fmt(L[i].tiles.length), k < f);
  }
  // каталог таблиц ссылок: шапка +577 число, +581 смещение; запись {u32 смещение, u32 размер}
  const n = buf.readUInt32BE(577), at = buf.readUInt32BE(581), sz = [], l0 = [];
  for (let b = 0; b < n; b++) {
    const o = buf.readUInt32BE(at + b * 8), s = buf.readUInt32BE(at + b * 8 + 4);
    if (!o) continue;
    sz.push(s);
    const lv = gm.readRefTable(buf.subarray(o, o + s));
    l0.push(lv[0] ? lv[0].length : 0);
  }
  row('GDB: таблица ссылок XAC → GDB на блок, б', '65 000, медиана 3 286', 65000, top(sz), 'медиана ' + fmt(med(sz)) + ', таблиц ' + sz.length);
  row('GDB: записей L0 в таблице ссылок', '1 129, медиана 160', 1129, top(l0), 'медиана ' + med(l0));
}

// ---- LIT: блоки, витки структур, индексы 0x32, точки
function litRows(root) {
  const o = KS.open([path.join(root, 'pkgdb', 'LIT')]);
  const loops = {}, idx = [], pois = [];
  let size = 0, own = 0, depth = 0;
  for (let i = 0; i < o.cat.length; i++) {
    const b = o.L.block(o.cat[i]), els = o.get(i).els;
    size = Math.max(size, b.length);
    if ((els[0] || {}).type !== 0x18) own = Math.max(own, b.length);   // 0x18 — перенесённые заводские таблицы
    let n32 = 0;
    // витки: первый — в самой записи (keys), остальные — следующие элементы с loop
    els.forEach((e, j) => {
      if (e.loop) return;
      if (e.type === 0x32) n32++;
      let n = e.keys ? 1 : 0;
      for (let q = j + 1; els[q] && els[q].loop; q++) n++;
      loops[e.type] = Math.max(loops[e.type] || 0, n);
    });
    idx.push(n32);
    const dc = D.dict(b);
    if (dc) depth = Math.max(depth, D.depthOf(dc.codes));
    if ((els[0] || {}).type === 0x23) pois.push(litpoi.poisOf(o.schema, b, i).length);
  }
  o.L.vols.forEach((v) => fs.closeSync(v.fd));
  row('LIT: блок, б', '< 64 КБ', 65535, size, 'свои ≤ ' + fmt(own) + ', остальное — заводские таблицы 0x18');
  row('LIT: имён в списке `0x30` / `0x31`', '50 (`LIST_MAX`)', 50, Math.max(loops[0x30] || 0, loops[0x31] || 0),
      loops[0x30] + ' / ' + loops[0x31]);
  row('LIT: витков `0x34`', '100', 100, loops[0x34] || 0);
  row('LIT: точек в блоке', '511 (тайлы 0x23)', 511, top(pois));
  row('LIT: витков узла `0x33` (группа 39)', '57', 57, loops[0x33] || 0);
  row('LIT: витков категорий у города `0x03`', '53', 53, loops[0x03] || 0);
  row('LIT: индексов `0x32` в блоке', '143', 143, top(idx));
  row('LIT: глубина словаря (код в коде)', '17 (выборка, медиана 6)', 17, depth);
}

if (require.main === module) {
  const root = process.argv[2] || 'out/cyprus';
  const t0 = Date.now();
  xacRows(root);
  gdbRows(root);
  litRows(root);
  console.log('набор ' + root + ' против заводских максимумов (CLAUDE.md, «Пределы памяти»)\n');
  console.log('| часть | у завода | у нас | |');
  console.log('|---|---|---|---|');
  let bad = 0;
  for (const r of rows) {
    if (r.over) bad++;
    const our = (r.our === null ? 'не замерено' : fmt(r.our)) + (r.note ? ' (' + r.note + ')' : '');
    console.log('| ' + r.part + ' | ' + r.fac + ' | ' + our + ' | ' + (r.over === null ? '—' : r.over ? 'ПРЕВЫШЕНИЕ' : 'ок') + ' |');
  }
  console.log('\n' + (bad ? 'ВЫХОД ЗА ЗАВОДСКОЙ МАКСИМУМ: ' + bad : 'в пределах завода') +
              ' (' + ((Date.now() - t0) / 1000).toFixed(1) + ' с)');
  process.exit(bad ? 1 : 0);
}
