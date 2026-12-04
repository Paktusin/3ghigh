'use strict';
// Выравнивание полей-смещений внутри разделов XAC — как у завода.
// Использование: node src/align.js <каталог-набора>
//
// SH-4 на mov.w с нечётного адреса и mov.l с некратного 4 бросает исключение.
// 04.12 машина упала так: SIGBUS в xac_get_names_of_vector (FUN_08274558,
// 0x0827467e) — область ссылок ZE-NAMEN (+0x50) у наших тайлов начиналась с
// некратного 4 смещения (docs/boot.md, «Зависание на 13 %»).
//
// Таблица ниже — поля шапок разделов, у которых у ЗАВОДА остаток от деления
// на 4 нулевой во всех просмотренных разделах (замер 04.12: 300 файлов
// `_1.xac` и 300 `_2.xac`, 45 `.ort`; в скобках — сколько разделов с полем).
// Почему каждое из них выровнено, по коду проверено только для ZE-NAMEN +0x50
// (КОД + ДАМП); остальное — ЗАВОД: держим как у завода, раз читатель может
// брать слова по этим адресам. Нулевое поле не проверяется (области нет).
//
// В таблицу попадают и длины (у завода они тоже всегда кратны 4).
const fs = require('fs');
const path = require('path');
const fldb = require('./fldb');
const xac = require('./xac');

const FIELDS = {
  // _1.xac
  'ZE-NAMEN': [0x1c, 0x20, 0x28, 0x34, 0x38, 0x40, 0x50, 0x54, 0x5c, 0x60], // 289/289
  'ZE-NAMEN-MMI': [0x1c, 0x24, 0x30, 0x38],                                 // 289 / 288
  'ZF-NAMEN': [0x1c, 0x28, 0x34],                                           // 300/300 (_1 и _2)
  'HAUSNUMMERN': [0x1c, 0x28],                                              // 285/285
  'LOCAL POIS': [0x1c, 0x24, 0x30, 0x34, 0x38, 0x4c, 0x58],                 // 286…289
  // _2.xac
  'LAYER 1 VERWEISE': [0x1c, 0x20, 0x28],                                   // 296/296
  // .ort
  'ORTSNAMEN': [0x1c, 0x28, 0x34, 0x38, 0x40, 0x4c, 0x54, 0x60],            // 45/45
};

// Проверить один файл тайла/индекса: список нарушений.
function checkFile(name, buf) {
  const bad = [];
  let list;
  try { list = xac.sections(buf).list; } catch (e) { return bad; }
  for (const s of list) {
    if (s.offset % 4) bad.push(`${name}: раздел ${s.name} с некратного 4 смещения ${s.offset}`);
    const fields = FIELDS[s.name.trim()];
    if (!fields) continue;
    for (const o of fields) {
      if (o + 4 > s.total) continue;
      const v = buf.readUInt32BE(s.offset + o);
      if (v % 4) bad.push(`${name}: ${s.name.trim()} +0x${o.toString(16)} = ${v} (mod 4 = ${v % 4}; у завода всегда 0)`);
    }
  }
  return bad;
}

// Все файлы XAC набора (_1/_2.xac, .ort, .plz, .poi, .xah).
function check(root) {
  const pk = path.join(root, 'pkgdb');
  const out = { files: 0, bad: [] };
  if (!fs.existsSync(pk)) return out;
  for (const d of fs.readdirSync(pk)) {
    if (!/^XAC/.test(d)) continue;
    for (const f of fs.readdirSync(path.join(pk, d))) {
      if (!f.toLowerCase().endsWith('.db')) continue;
      const db = fldb.open(path.join(pk, d, f));
      for (const e of fldb.entries(db)) {
        if (!/\.(xac|ort|plz|poi|xah)$/i.test(e.name)) continue;
        out.files++;
        out.bad.push(...checkFile(e.name, fldb.read(db, e)));
      }
    }
  }
  return out;
}

module.exports = { FIELDS, checkFile, check };

if (require.main === module) {
  const root = process.argv[2];
  if (!root) { console.error('использование: node src/align.js <каталог-набора>'); process.exit(1); }
  const r = check(root);
  for (const b of r.bad.slice(0, 30)) console.log('  ' + b);
  console.log(`выравнивание как у завода: файлов ${r.files}, нарушений ${r.bad.length}`);
  process.exit(r.bad.length ? 1 : 0);
}
