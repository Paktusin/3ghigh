'use strict';
// Сверка выравнивания полей разделов XAC (src/align.js).
const test = require('node:test');
const assert = require('node:assert');
const align = require('./align');
const ze = require('./zenamen');

const section = () => ze.buildSection({
  names: ['ALPHA', 'BETA', 'GAMMA'], version: 2, label: 'ZE-NAMEN',
  refs: [[{ block: 0, recs: [1] }], null, [{ block: 1, recs: [2, 3] }]], blocks: 2,
});

test('свой раздел ZE-NAMEN проходит сверку', () => {
  assert.deepStrictEqual(align.checkFile('t', section()), []);
});

test('некратная 4 область ссылок ловится — как на машине 04.12', () => {
  const b = section();
  b.writeUInt32BE(b.readUInt32BE(0x50) + 3, 0x50);
  const bad = align.checkFile('t', b);
  assert.strictEqual(bad.length, 1);
  assert.match(bad[0], /ZE-NAMEN \+0x50/);
});

test('нулевое поле (области нет) не проверяется', () => {
  const b = section();
  b.writeUInt32BE(0, 0x5c); b.writeUInt32BE(0, 0x60);
  assert.deepStrictEqual(align.checkFile('t', b), []);
});
