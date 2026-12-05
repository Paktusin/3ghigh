'use strict';
// Эмуляция старта навигации на настоящем коде прошивки — проверка всего набора.
// Использование: node src/emuboot.js <каталог-набора>
//
// Гоняет сценарии Ghidra (tools/emu/*.java, p-code SH-4 с ловушкой выравнивания
// SH-4 — EmuGdb.misaligned) на клоне проекта fw/ghidra:
//   0. EmuBoot — подъём базы при старте FUN_08eb280c(0): 7 фаз DBM с потоком CDM;
//   1. EmuNames — open_database фазами DBM, тайл у машины в DBM
//      (acdbm_prepare_start_fe) по положению в каждом тайле XAC, объект ZF
//      CRGXacMap, по блокам — проверка IPD и FUN_082b5474 → names_of_vector
//      (FUN_08274558), как в главном цикле ZF: путь, уронивший машину
//      04.12 (SIGBUS на невыровненной ZE-NAMEN, docs/boot.md, «Зависание на 13 %»);
//   2. EmuLit — куча NDL, lit_open, CXacDb (0x08cf4014) и openLit потока LIT (0x08f08408);
//   3. EmuGdb — открытие тома GDB и обход тайлов: кластеры, где есть тайл,
//      которого нет в других кластерах, плюс по два прочих на уровень.
// Падает при SIGBUS, сбое открытия, незагруженном тайле XAC, проверке прошивки
// (ассерте) вне списка известных артефактов обвязки и плохом тайле GDB.
//
// Ghidra: GHIDRA_HOME или C:/Users/paktus/tools/ghidra_12.1.4_PUBLIC.
// Клон проекта (1,4 ГБ) — out/ghidra-emu, делается один раз.
const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');
const gm = require('./gdb');
const fldb = require('./fldb');

const ROOT = path.join(__dirname, '..');
const GHIDRA = process.env.GHIDRA_HOME || 'C:/Users/paktus/tools/ghidra_12.1.4_PUBLIC';
const PROJ = path.join(ROOT, 'out', 'ghidra-emu');

// Положение машины внутри каждого тайла XAC (долгота+широта), по одному на тайл.
// Новый тайл без положения здесь даст «тайл не загружен» — добавить точку.
const PLACES = ['33.04+34.68', '32.9+35.2', '33.4+34.95', '33.36+35.17'];

// Проверки прошивки, которые срабатывают из-за обвязки эмулятора, а не данных:
// «Can not shrink size» — CHeapManagement на своей куче эмулятора (размер
// блока ей неизвестен); так же и на заводском наборе.
const ARTEFACTS = [/Can not shrink size!/];

function cloneProject() {
  if (fs.existsSync(path.join(PROJ, 'p.gpr'))) return;
  const src = path.join(ROOT, 'fw', 'ghidra');
  console.log(`клон проекта Ghidra ${src} → ${PROJ} (один раз)`);
  fs.mkdirSync(PROJ, { recursive: true });
  fs.copyFileSync(path.join(src, 'p.gpr'), path.join(PROJ, 'p.gpr'));
  fs.cpSync(path.join(src, 'p.rep'), path.join(PROJ, 'p.rep'), { recursive: true });
}

// Прогон сценария; возвращает строки вывода сценария (без служебных строк Ghidra).
function run(script, args) {
  for (const f of fs.readdirSync(PROJ)) if (f.startsWith('p.lock')) fs.rmSync(path.join(PROJ, f));
  const win = process.platform === 'win32';
  const head = path.join(GHIDRA, 'support', win ? 'analyzeHeadless.bat' : 'analyzeHeadless');
  // В cmd запятая делит аргументы — сценарии принимают «+» вместо запятой.
  const argv = [PROJ, 'p', '-process', 'MMI3GApplication', '-noanalysis', '-readOnly',
    '-scriptPath', path.join(ROOT, 'tools', 'emu'), '-postScript', script, ...args];
  const t0 = Date.now();
  const r = win
    ? spawnSync('cmd', ['/c', head, ...argv], { encoding: 'utf8', maxBuffer: 1 << 30 })
    : spawnSync(head, argv, { encoding: 'utf8', maxBuffer: 1 << 30 });
  const out = (r.stdout || '') + (r.stderr || '');
  const lines = [];
  const re = new RegExp(`^INFO  ${script.replace('.', '\\.')}> (.*?)(?: \\(GhidraScript\\))?\\s*$`);
  for (const ln of out.split(/\r?\n/)) {
    const m = re.exec(ln);
    if (m) lines.push(m[1]);
    else if (/^(ERROR|SCRIPT ERROR)|Exception/.test(ln)) lines.push('ОШИБКА GHIDRA ' + ln.trim());
  }
  console.log(`  ${script}: ${lines.length} строк, ${Math.round((Date.now() - t0) / 1000)} с`);
  return lines;
}

// Общие признаки отказа в выводе любого сценария.
function common(name, lines, bad) {
  for (const l of lines) {
    if (/^SIGBUS/.test(l)) bad.push(`${name}: ${l}`);
    else if (/^ОШИБКА/.test(l)) bad.push(`${name}: ${l}`);
    else if (/^ВЫХОД ЗА БЛОК/.test(l)) bad.push(`${name}: ${l}`); // запись за конец блока кучи (EmuGdb.wrote, дамп 03.12)
    else if (/^ЛИМИТ шагов/.test(l)) bad.push(`${name}: ${l}`);
    else if (/^ПРОВЕРКА/.test(l) && !ARTEFACTS.some((a) => a.test(l))) bad.push(`${name}: ${l}`);
  }
}

// Кластеры GDB для обхода: каждый тайл хотя бы раз + по два прочих на уровень.
function gdbCells(root) {
  const g = gm.openGdb(root);
  const h = gm.header(g);
  const cnt = new Map();
  const per = [];
  for (const L of h.levels) {
    const gr = gm.levelGrid(g, h, L);
    const cl = gr.entries.map((e) => gm.cluster(g, h, e.off, e.sz).tiles.map((t) => t.off));
    per.push(cl);
    for (const ts of cl) for (const o of ts) cnt.set(o, (cnt.get(o) || 0) + 1);
  }
  const out = [];
  per.forEach((cl, l) => {
    let other = 0;
    cl.forEach((ts, c) => {
      if (ts.some((o) => cnt.get(o) === 1)) out.push(`${l}:${c}`);
      else if (other < 2 && ts.length) { out.push(`${l}:${c}`); other++; }
    });
  });
  return out;
}

function xacTiles(root) {
  const tiles = [];
  const pk = path.join(root, 'pkgdb');
  for (const d of fs.readdirSync(pk)) {
    if (!/^XAC/.test(d)) continue;
    for (const f of fs.readdirSync(path.join(pk, d))) {
      if (!f.toLowerCase().endsWith('.db')) continue;
      for (const e of fldb.entries(fldb.open(path.join(pk, d, f)))) if (/_1\.xac$/i.test(e.name)) tiles.push(e.name);
    }
  }
  return tiles;
}

function main(root) {
  root = path.resolve(root);
  if (!fs.existsSync(path.join(GHIDRA, 'support'))) {
    console.error(`нет Ghidra в ${GHIDRA} — задать GHIDRA_HOME`);
    return 1;
  }
  cloneProject();
  const bad = [];

  // подъём базы при старте: FUN_08eb280c(0), 7 фаз DBM, потоки DBM и CDM (docs/boot.md)
  console.log('EmuBoot: подъём базы DBM (7 фаз) с потоком CDM');
  const bo = run('EmuBoot.java', [root, '8e87b04+8eb280c:0', '200000000', PLACES[0]]);
  common('EmuBoot', bo, bad);
  const bi = bo.find((l) => /^ИТОГ/.test(l));
  if (bi) console.log('  ' + bi);
  if (!bi || !/фаз 7\/7, SIGBUS 0, проверок 0,.*completed true, end true.*r0=0$/.test(bi)) bad.push(`EmuBoot: ${bi || 'нет итога'}`);
  // шаги цикла mmi_most после «UpdateWait» (docs/boot.md): прогресс без «Update Error» (код 0, позиция = конец),
  // нет «CD ERROR» (проверка носителя 0) и запроса носителя (геттер DBM 0); на заводе — так же
  // шаг 1 NDL FUN_08236b50 = 0: объектов LIT/CXacDb в загрузчике нет — «открывать базы» (завод 05.12 — так же)
  const after = [/^прогресс 0x08eb2664: статус 3, код 0, позиция (\d+) \/ \1,/, /^проверка носителя 0x08e8bf60 = 0$/, /^геттер DBM 0x08ebcb6c = 0,/,
    /^NDL шаг 1 FUN_08236b50 = 0,/];
  for (const re of after) if (!bo.some((l) => re.test(l))) bad.push(`EmuBoot: нет строки ${re}`);

  console.log('EmuNames: open_database, тайл у машины, имена векторов по блокам');
  const n = run('EmuNames.java', [root, '0', '120', '1', '5000000', PLACES.join('/')]);
  common('EmuNames', n, bad);
  const loaded = new Set();
  for (const l of n) {
    const m = /load_data: file '([^']+_1\.xac)'/.exec(l);
    if (m) loaded.add(m[1]);
    if (/^open_database: r0=(-?\d+)/.test(l) && !/r0=0,/.test(l)) bad.push(`EmuNames: ${l}`);
    if (/^ИТОГ/.test(l)) console.log('  ' + l);
  }
  for (const t of xacTiles(root)) if (!loaded.has(t)) bad.push(`EmuNames: тайл ${t} не загружен ни в одном положении (добавить точку в PLACES)`);
  if (!n.some((l) => /^ИТОГ: вызовов \d+, успешно [1-9]/.test(l))) bad.push('EmuNames: нет успешных вызовов');
  // путь машины 04.12: FUN_08edd868 как из zf_most_trace_position → FUN_082b5474
  if (!n.some((l) => /^путь ZF .*успешно [1-9]\d*, с названием [1-9]/.test(l))) bad.push('EmuNames: путь ZF не дал ни одного названия');
  for (const l of n) if (/^(путь ZF|IPD), блок/.test(l)) bad.push(`EmuNames: ${l}`);
  // объект CRGXacMap (0x09cafd0c) и xac_acdblib_init из первого вызова главного цикла ZF
  if (!n.some((l) => /^CRGXacMap: объект 0x[1-9a-f][0-9a-f]*, xac_acdblib_init 0x1,/.test(l))) bad.push('EmuNames: CRGXacMap не создан или xac_acdblib_init не прошёл');

  console.log('EmuLit: куча NDL, lit_open, CXacDb, openLit потока LIT');
  const li = run('EmuLit.java', [root, '30000000', 'lwt']);
  common('EmuLit', li, bad);
  const it = li.find((l) => /^ИТОГ/.test(l));
  if (it) console.log('  ' + it);
  if (!it || !/статус 0,/.test(it) || /r0=0x0,/.test(it)) bad.push(`EmuLit: ${it || 'нет итога'}`);
  // поток LIT при старте: openLit 0x08f08408 (docs/boot.md, «Поток LIT»)
  const ol = li.find((l) => /^openLit/.test(l));
  if (ol) console.log('  ' + ol);
  if (!ol || !/r0=0x1,.*SIGBUS 0$/.test(ol)) bad.push(`EmuLit: ${ol || 'openLit не дошёл'}`);
  if (!li.some((l) => /CLwtPoiSearchManager::init Memory for \d+ Pois allocated/.test(l))) bad.push('EmuLit: CLwtPoiSearchManager::init не выделил память');

  console.log('EmuGdb: открытие тома и обход тайлов');
  const gdb = fs.readdirSync(path.join(root, 'pkgdb', 'GDB')).filter((f) => /\.gdb$/i.test(f));
  const cells = path.join(PROJ, 'cells.txt');
  fs.writeFileSync(cells, gdbCells(root).join('\n') + '\n');
  for (const f of gdb) {
    const gl = run('EmuGdb.java', [path.join(root, 'pkgdb', 'GDB', f), '8cb20f0', '50000000', '0', cells]);
    common(`EmuGdb ${f}`, gl, bad);
    const open = gl.find((l) => /^открытие тома/.test(l));
    const sum = gl.find((l) => /^тайлов всего/.test(l));
    if (open) console.log('  ' + open);
    if (sum) console.log('  ' + sum);
    if (!open || /r0=-/.test(open)) bad.push(`EmuGdb ${f}: ${open || 'том не открыт'}`);
    if (!sum || !/плохих 0$/.test(sum)) bad.push(`EmuGdb ${f}: ${sum || 'нет итога обхода'}`);
    for (const l of gl) if (/^(ТАЙЛ|кластер не загрузился|ЧТЕНИЕ мимо)/.test(l)) bad.push(`EmuGdb ${f}: ${l}`);
  }

  for (const b of bad.slice(0, 40)) console.log('  НЕ ТАК ' + b);
  console.log(`эмуляция старта на коде прошивки: ${bad.length ? 'нарушений ' + bad.length : 'нарушений нет'}`);
  return bad.length ? 1 : 0;
}

module.exports = { gdbCells, PLACES, ARTEFACTS };

if (require.main === module) {
  const root = process.argv[2];
  if (!root) { console.error('использование: node src/emuboot.js <каталог-набора>'); process.exit(1); }
  process.exit(main(root));
}
