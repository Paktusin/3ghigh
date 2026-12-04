'use strict';
// Автономные тесты адресной иерархии ZE-NAMEN-MMI.
const test = require('node:test');
const assert = require('node:assert');
const { mmiHeader, mmiTree, mmiBuildTree, MMI_REC } = require('./zenamen');
const ze = require('./zenamen');

// Собрать раздел из дерева: шапка 60 байт, затем три байта на имя.
function section(rows) {
  const body = mmiBuildTree(rows);
  const out = Buffer.alloc(60 + body.length);
  out.write('ZE-NAMEN-MMI'.padEnd(16, ' '), 0, 16, 'latin1');
  out.writeUInt32BE(out.length - 20, 0x10);
  out.writeUInt32BE(0x00020000, 0x14);
  out.writeUInt32BE(rows.length, 0x18);
  out.writeUInt32BE(60, 0x1c);
  out.writeUInt32BE(body.length, 0x20);
  body.copy(out, 60);
  return out;
}

const tree = [
  { flags: 0x38, parent: null },   // корень: страна
  { flags: 0x74, parent: 0 },      // город
  { flags: 0x80, parent: 1 },      // улица
  { flags: 0xc0, parent: 1 },      // улица
];

test('дерево читается обратно тем же деревом', () => {
  const rows = mmiTree(section(tree));
  assert.strictEqual(rows.length, tree.length);
  assert.strictEqual(rows[0].parent, null, 'корень без родителя');
  assert.strictEqual(rows[2].parent, 1);
  assert.deepStrictEqual(rows.map((r) => r.flags), tree.map((r) => r.flags));
});

test('бит 7 отмечает лист', () => {
  const rows = mmiTree(section(tree));
  assert.deepStrictEqual(rows.map((r) => r.leaf), [false, false, true, true]);
});

test('шапка: длина первой области равна имён × 3', () => {
  const sec = section(tree);
  const h = mmiHeader(sec);
  assert.strictEqual(h.names, tree.length);
  assert.strictEqual(h.tree.len, tree.length * MMI_REC);
  assert.strictEqual(h.version, 0x00020000);
});

test('корень записывается как 0xFFFF', () => {
  const body = mmiBuildTree(tree);
  assert.strictEqual(body.readUInt16BE(1), 0xffff);
  assert.strictEqual(body.readUInt16BE(1 + MMI_REC), 0);
});

// --- раскладка имён между ключами: чтение и запись ------------------------

test('имена: свой раздел читается обратно теми же именами', () => {
  const names = ['ACHNA', 'AGIA NAPA', 'AGIOS THEODOROS', 'AKAKI', 'LARNACA', 'LEMESOS',
                 'LIMASSOL', 'NICOSIA', 'PAFOS', 'PARALIMNI', 'POLIS', 'STROVOLOS'];
  const b = ze.buildSection({ names, country: 113, version: 3 });
  const h = ze.header(b);
  assert.equal(h.version, 3, 'версия ORTSNAMEN');
  assert.equal(h.country, 113, 'номер страны на месте');
  assert.equal(h.index.names, names.length);
  assert.equal(h.keys, Math.ceil(names.length / ze.STRIDE), 'ключей ceil(имён/16)');

  const r = ze.allNames(b, h);
  assert.equal(r.err, null, 'разбор без ошибок');
  assert.deepEqual(r.names, names, 'имена те же');
  assert.equal(r.end, r.len, 'поток съеден ровно до последнего байта');
});

test('имена: приставка берётся от предыдущего имени, ключ её не наследует', () => {
  const names = [];
  for (let i = 0; i < 40; i++) names.push('LIMASSOL STREET ' + String(i).padStart(2, '0'));
  const b = ze.buildSection({ names });
  const h = ze.header(b);
  // у имени на ключе приставки быть не может: блок читается с него
  for (let k = 0; k < h.keys; k++) {
    assert.equal(b[h.perName.off + k * ze.STRIDE * 2 + 1] & 0x1f, 0,
      'имя ' + k * ze.STRIDE + ' — на ключе, приставка должна быть нулевой');
  }
  // у соседнего имени приставка ненулевая: тексты почти одинаковые
  assert.ok((b[h.perName.off + 3] & 0x1f) > 0, 'у второго имени приставка есть');
  assert.deepEqual(ze.allNames(b, h).names, names, 'и всё равно читается обратно');
});

test('имена: ключи стоят на каждом шестнадцатом и указывают в поток', () => {
  const names = [];
  for (let i = 0; i < 35; i++) names.push('NAME' + String(i).padStart(3, '0'));
  const b = ze.buildSection({ names });
  const h = ze.header(b);
  const ks = ze.keys(b, h);
  assert.equal(ks.length, 3);
  ks.forEach((k, i) => {
    assert.equal(k.name, i * ze.STRIDE, 'ключ ' + i + ' стоит на своём имени');
    assert.equal(k.key, names[i * ze.STRIDE].slice(0, 8), 'текст ключа');
    const r = ze.nameAt(b, k.offset, ze.tokens(b, h), h);
    assert.equal(r.text, names[i * ze.STRIDE], 'по смещению ключа лежит его имя');
  });
});

test('имена: байт 0x02 в имени отвергается, пустой список тоже', () => {
  assert.throws(() => ze.buildSection({ names: ['A\u0002B'] }), /0x02/);
  assert.throws(() => ze.buildSection({ names: [] }), /пустой список/);
});

test('распаковка: приставка длиннее предыдущего имени означает повтор', () => {
  // ровно этим приёмом пользуется завод: такое имя занимает в потоке ноль байт
  const tok = [Buffer.from([2])];
  const prev = Buffer.from('GIBRALTAR\0', 'latin1');
  const r = ze.unpackName(Buffer.alloc(0), 0, tok, prev, 20);
  assert.equal(r.name.toString('latin1'), 'GIBRALTAR');
  assert.equal(r.end, 0, 'поток не сдвинулся');
  assert.equal(r.inherited, true);
});

test('список пар: у тайлового раздела шаг варинтом, у .ort — два байта', () => {
  // Соберём поток вручную: имя, затем список пар. Флаги ставим бит 7.
  const tok = [Buffer.from([2])];
  const stream = Buffer.from([
    3, 2, 0x41, 0x42, 2,          // имя «AB» и конец
    0x81, 0x05,                   // пара со старшим битом, затем байт без него
    3, 2, 0x43, 0x44, 2,          // имя «CD»
  ]);
  // варинт: 0x81 -> значение 1 (<0x7e) -> шаг 1; 0x05 -> шаг 1, цепочка кончилась
  let p = 5, b;
  do { b = stream[p]; const v = b & 0x7f; p += v < 0x7e ? 1 : (v === 0x7e ? 2 : 3); } while (b & 0x80);
  assert.equal(p, 7, 'варинт съел два байта');
  assert.equal(ze.unpackName(stream, p, tok, Buffer.alloc(0), 0).name.toString('latin1'), 'CD');

  // шаг 2 съел бы четыре байта и встал бы не туда — потому у .ort и тайлов
  // разные режимы, и по ним разделы и различаются
  let q = 5; do { b = stream[q]; q += 2; } while (b & 0x80);
  assert.equal(q, 9, 'шаг 2 съедает больше');
});

test('имена тайла: раздел версии 2 читается тем же кодом, что и .ort', () => {
  // Собираем раздел версии 2 своим писателем и читаем обратно.
  const names = ['RRUGA ABAZ SHEHU', 'RRUGA DOGANES', 'RRUGA PAVARESIA', 'BERAT', 'MORAVE'];
  const b = ze.buildSection({ names, version: 2, label: 'ZE-NAMEN' });
  const h = ze.header(b);
  assert.equal(h.version, 2);
  const r = ze.allNames(b, h);
  assert.equal(r.err, null);
  assert.deepEqual(r.names, names);
  assert.equal(r.end, r.len, 'поток съеден ровно');
});

// ---------------------------------------------------------------------------
// Область ссылок «имя -> дорога» (+0x50).

// Собрать раздел с одной только шапкой и областью ссылок.
function refSection(names, groups) {
  const bodies = groups.map((g) => {
    const out = [];
    for (const n of g.names) {
      out.push(0x80 | (n.nid >> 8), n.nid & 0xff);
      for (const r of n.recs) { const v = r << 1; out.push(v >> 8, v & 0xff); }
    }
    return Buffer.from(out);
  });
  const parts = [];
  let len = 0;
  groups.forEach((g, i) => {
    if (len % 4) { parts.push(Buffer.alloc(4 - (len % 4))); len += 4 - (len % 4); }
    const head = Buffer.alloc(8);
    head.writeUInt16BE(g.block, 0);
    head.writeUInt32BE(bodies[i].length, 4);
    parts.push(head, bodies[i]);
    len += 8 + bodies[i].length;
  });
  if (len % 4) { parts.push(Buffer.alloc(4 - (len % 4))); len += 4 - (len % 4); }
  const tail = Buffer.alloc(8); tail.writeUInt16BE(0xffff, 0);
  parts.push(tail); len += 8;
  const refs = Buffer.concat(parts);
  const out = Buffer.alloc(0x64 + refs.length);
  out.writeUInt16BE(2, 0x14);
  out.writeUInt32BE(names, 0x24);
  out.writeUInt32BE(0x64, 0x50);
  out.writeUInt32BE(refs.length, 0x54);
  refs.copy(out, 0x64);
  return out;
}

const groups = [
  { block: 0, names: [{ nid: 5, recs: [3081, 3085] }, { nid: 6, recs: [17] }] },
  { block: 1, names: [{ nid: 5, recs: [1] }] },
];

test('область ссылок читается группа за группой и съедается ровно', () => {
  const d = refSection(190, groups);
  const r = ze.refGroups(d);
  assert.strictEqual(r.err, null);
  assert.strictEqual(r.end, r.len, 'область съедена ровно');
  assert.deepStrictEqual(r.groups.map((g) => g.block), [0, 1]);
  assert.deepStrictEqual(r.groups[0].names, groups[0].names);
  assert.deepStrictEqual(r.groups[1].names, groups[1].names);
});

test('ключ 0xFFFF кончает область полной восьмибайтовой шапкой', () => {
  const d = refSection(190, groups);
  const h = ze.header(d);
  // тело последней группы кончается раньше области ровно на концевик
  const r = ze.refGroups(d);
  assert.strictEqual(r.end, h.refs.len);
});

test('список блоков имени: три длины элемента', () => {
  // 0x05 без старшего бита — один элемент, значение 5
  assert.deepStrictEqual(ze.readPairs(Buffer.from([0x05]), 0).pairs, [5]);
  // старший бит — «есть следующий»
  assert.deepStrictEqual(ze.readPairs(Buffer.from([0x81, 0x02]), 0).pairs, [1, 2]);
  // 0x7e — значение 126 + байт1, 0x7f — 15 бит из двух байт
  assert.deepStrictEqual(ze.readPairs(Buffer.from([0xfe, 0x0a, 0x7f, 0x01, 0x23]), 0).pairs,
    [136, 0x123]);
});

// ---------------------------------------------------------------------------
// Писатель области ссылок.

const withRefs = {
  names: ['ANO POLEMIDIA', 'GRIVA DIGENI', 'LEDRA STREET', 'LEMESOS'],
  refs: [null, [{ block: 2, recs: [7] }, { block: 0, recs: [3, 4] }],
         [{ block: 1, recs: [9] }], null],
  blocks: 3, version: 2, label: 'ZE-NAMEN',
};

test('писатель: область ссылок читается обратно теми же группами', () => {
  const d = ze.buildSection(withRefs);
  const r = ze.refGroups(d);
  assert.strictEqual(r.err, null);
  assert.strictEqual(r.end, r.len, 'область съедена ровно');
  assert.deepStrictEqual(r.groups.map((g) => g.block), [0, 1, 2], 'группа на каждый блок');
  assert.deepStrictEqual(r.groups[0].names, [{ nid: 1, recs: [3, 4] }]);
  assert.deepStrictEqual(r.groups[1].names, [{ nid: 2, recs: [9] }]);
  assert.deepStrictEqual(r.groups[2].names, [{ nid: 1, recs: [7] }]);
});

test('писатель: список блоков имени совпадает с набором групп', () => {
  const d = ze.buildSection(withRefs);
  const h = ze.header(d);
  const stream = d.subarray(h.stream.off, h.stream.off + h.stream.len);
  const tok = ze.tokens(d, h);
  let p = 0, prev = Buffer.alloc(0);
  const got = [];
  for (let i = 0; i < h.index.names; i++) {
    const flags = d[h.perName.off + i * 2 + 1];
    const u = ze.unpackName(stream, p, tok, prev, i % 16 === 0 ? 0 : flags & 0x1f);
    let q = u.end;
    if (flags & 0x80) { const z = ze.readPairs(stream, q); got.push(z.pairs); q = z.end; }
    else got.push(null);
    prev = Buffer.concat([u.name, Buffer.from([0])]);
    p = q;
  }
  assert.strictEqual(p, stream.length, 'поток съеден ровно');
  assert.deepStrictEqual(got, [null, [0, 2], [1], null]);
});

test('писатель: счётчики +0x48 и +0x4c считают метки и ссылки', () => {
  const h = ze.header(ze.buildSection(withRefs));
  assert.strictEqual(h.stream.a, 3, 'меток имени');
  assert.strictEqual(h.stream.b, 4, 'ссылок на векторы');
});

test('писатель: номер записи вне маски 0x7FFE отвергается', () => {
  assert.throws(() => ze.buildSection({
    names: ['A', 'B'], refs: [null, [{ block: 0, recs: [0x4000] }]], blocks: 1, version: 2,
  }), /вне маски/);
});

test('список блоков: три длины элемента и обратно', () => {
  for (const v of [0, 5, 125, 126, 300, 381, 382, 0x1234, 0x7fff]) {
    const b = Buffer.from(ze.pairBytes(v, false));
    assert.deepStrictEqual(ze.readPairs(b, 0).pairs, [v], 'значение ' + v);
  }
});

test('ZE-NAMEN-MMI: раздел собирается и читается тем же деревом', () => {
  const rows = [{ flags: 0x3f, parent: null }, { flags: 0x3c, parent: 0 },
                { flags: 0xc0, parent: 1 }, { flags: 0xc0, parent: 1 }];
  const sec = ze.mmiBuildSection(rows);
  // длина у завода: выравненный конец дерева плюс замыкающее слово
  assert.strictEqual(sec.length, Math.ceil((60 + rows.length * 3) / 4) * 4 + 4);
  assert.strictEqual(sec.readUInt32BE(0x10), sec.length - 20, 'длина в шапке');
  assert.strictEqual(sec.readUInt32BE(0x28), 4, 'постоянное поле +0x28');
  assert.strictEqual(sec.readUInt32BE(sec.length - 4), 0x46424278, 'замыкающее слово');
  const back = ze.mmiTree(sec);
  assert.deepStrictEqual(back.map((r) => r.flags), rows.map((r) => r.flags));
  assert.deepStrictEqual(back.map((r) => r.parent), [null, 0, 1, 1]);
  assert.deepStrictEqual(back.map((r) => r.leaf), [false, false, true, true]);
});

test('.ort: таблица родителей, FBBx и пары — по заводу; подъём как у прошивки', () => {
  const names = ['AGIA NAPA', 'CYPRUS', 'LARNAKA', 'LEMESOS', 'PAFOS'];
  const c = names.indexOf('CYPRUS');
  const parents = names.map((_, i) => (i === c ? 0x3fffff : (15 << 18 | c) >>> 0));
  const sec = ze.buildSection({ names, country: 113, version: 3, ort: { parents, parts: Buffer.from([0x46, 0x09]) } });
  assert.equal(sec.readUInt32BE(0x1c), 0x68, 'ключи после шапки 0x68');
  assert.equal(sec.readUInt32BE(0x48), names.length);
  assert.equal(sec.readUInt32BE(0x50), names.length * 3);
  assert.equal(sec.readUInt32BE(0x4c) % 4, 0);
  assert.equal(sec.toString('latin1', sec.readUInt32BE(0x54), sec.readUInt32BE(0x54) + 4), 'FBBx');
  assert.equal(sec.readUInt32BE(0x58), 4);
  assert.equal(sec.readUInt32BE(0x5c), 1);
  assert.equal(sec.readUInt32BE(0x64), 4, 'пара + добивка до 4');
  assert.equal(sec.readUInt32BE(0x60) + 4, sec.length);
  for (let i = 0; i < names.length; i++) {
    const p = ze.ortParent(sec, i);
    if (i === c) assert.equal(p, 0x3ffff, 'страна — корень');
    else { assert.equal(p, c); assert.equal(ze.ortParent(sec, p), 0x3ffff); }
  }
  const all = ze.allNames(sec);
  assert.equal(all.err, null);
  assert.deepEqual(all.names, names);
});

// Каждая область раздела — с кратного 4 смещения, как у завода (+0x34, +0x40,
// +0x50, +0x5c кратны 4 у 289/289 заводских тайловых разделов). Невыровненная
// область ссылок валит прошивку: SIGBUS в xac_get_names_of_vector (дамп 04.12,
// docs/boot.md, «Зависание на 13 %»). Перебираем число имён и длину имён,
// чтобы длины слов на имя и потока давали все остатки от деления на 4.
test('раздел: смещения областей кратны 4 при любых длинах, читается обратно', () => {
  for (let n = 1; n <= 9; n++) for (let len = 1; len <= 4; len++) {
    const names = Array.from({ length: n }, (_, i) => 'N' + 'X'.repeat(len) + String.fromCharCode(65 + i));
    const refs = names.map((_, i) => (i % 2 ? null : [{ block: i % 3, recs: [i + 1] }]));
    const b = ze.buildSection({ names, version: 2, label: 'ZE-NAMEN', refs, blocks: 3 });
    for (const o of [0x1c, 0x28, 0x34, 0x40, 0x50, 0x5c])
      assert.strictEqual(b.readUInt32BE(o) % 4, 0, `+0x${o.toString(16)} при ${n} именах длины ${len}`);
    assert.strictEqual(b.length % 4, 0);
    const h = ze.header(b);
    const all = ze.allNames(b, h);
    assert.strictEqual(all.err, null);
    assert.deepStrictEqual(all.names.map((x) => (typeof x === "string" ? x : x.text)), names);
    const r = ze.refGroups(b, h);
    assert.strictEqual(r.err, null);
    assert.strictEqual(r.end, r.len, 'область ссылок съедена ровно');
  }
});

test('.ort: таблица токенов с кратного 4 смещения при нечётном числе имён', () => {
  for (const n of [1, 2, 3, 5]) {
    const names = Array.from({ length: n }, (_, i) => 'TOWN' + String.fromCharCode(65 + i));
    const b = ze.buildSection({ names, ort: { parents: names.map(() => 0x3fffff), parts: Buffer.from([0x46, 0x09]) } });
    for (const o of [0x34, 0x40, 0x4c, 0x54, 0x60]) assert.strictEqual(b.readUInt32BE(o) % 4, 0, `+0x${o.toString(16)} при ${n} именах`);
  }
});
