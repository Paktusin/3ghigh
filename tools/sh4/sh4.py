"""Разбор MMI3GApplication (SH4A LE) без Ghidra: capstone + литеральный пул.

  uv run --with capstone python -I tools/sh4/sh4.py dis   <va> <len hex>   дизассемблер со строками пула
  uv run --with capstone python -I tools/sh4/sh4.py start <va>             кандидаты начала функции (sts.l pr,@-r15)
  uv run --with capstone python -I tools/sh4/sh4.py words <va> <len hex>   слова u32 со строками
  uv run --with capstone python -I tools/sh4/sh4.py ptr   <va> ...          где в бинаре лежит указатель (слот пула)
  uv run --with capstone python -I tools/sh4/sh4.py ref   <slot> ...        какая mov.l @(disp,PC) грузит этот слот
  uv run --with capstone python -I tools/sh4/sh4.py imm16 <hex> ...         все mov.w @(disp,PC) с этим значением

Код и строки: VA = смещение + 0x08040000; данные от 0x09a2acd4: смещение = VA − 0x08041000.
Не называть файл dis.py: он перекроет модуль dis стандартной библиотеки.
"""
import os, re, struct, sys
BIN = os.path.join(os.path.dirname(__file__), '..', '..', 'out', 'ndr', 'MMI3GApplication')
B = open(BIN, 'rb').read()
CODE = 0x08040000       # VA начала файла: код и строки
DATA = 0x09a2acd4       # отсюда сегмент данных, он лежит со сдвигом
DSHIFT = 0x08041000
CODE_END = DATA - CODE  # конец кода в файле

def off(va): return va - CODE if va < DATA else va - DSHIFT
def va_of(o): return o + CODE if o < CODE_END else o + DSHIFT
def u16(va): return struct.unpack_from('<H', B, off(va))[0]
def u32(va): return struct.unpack_from('<I', B, off(va))[0]
def cstr(va):
    o = off(va); e = B.index(b'\0', o); return B[o:e].decode('latin1')
def ann(v):
    if 0x09000000 <= v < 0x09d00000:
        try:
            t = cstr(v)
            if len(t) > 2 and all(32 <= ord(c) < 127 or c in '\n\t' for c in t):
                return ' "%s"' % t[:100].replace('\n', '\\n')
        except Exception: pass
    return ''

def dis(a, n):
    import capstone
    md = capstone.Cs(capstone.CS_ARCH_SH, capstone.CS_MODE_SH4A | capstone.CS_MODE_LITTLE_ENDIAN)
    p = a
    while p < a + n:
        for i in md.disasm(B[off(p):off(a) + n], p):
            p = i.address + i.size
            extra = ''
            m = re.match(r'0x([0-9a-f]+),r\d+$', i.op_str)
            if i.mnemonic == 'mov.l' and m:
                try: v = u32(int(m.group(1), 16)); extra = ' ; =%08x%s' % (v, ann(v))
                except Exception: pass
            elif i.mnemonic == 'mov.w' and m:
                extra = ' ; =%d' % struct.unpack_from('<h', B, off(int(m.group(1), 16)))[0]
            print('%08x  %-8s %s%s' % (i.address, i.mnemonic, i.op_str, extra))
        if p < a + n:  # данные внутри кода (литеральный пул) — пропустить слово
            print('%08x  .word %04x' % (p, u16(p))); p += 2

cmd, args = sys.argv[1], sys.argv[2:]
if cmd == 'dis': dis(int(args[0], 16), int(args[1], 16))
elif cmd == 'start':
    va = int(args[0], 16)
    for a in range(va & ~1, va - 0x3000, -2):
        if u16(a) == 0x4f22: print(hex(a))
elif cmd == 'words':
    a = int(args[0], 16)
    for p in range(a, a + int(args[1], 16), 4): v = u32(p); print('%08x: %08x%s' % (p, v, ann(v)))
elif cmd == 'ptr':
    for h in args:
        v = struct.pack('<I', int(h, 16)); i = B.find(v); r = []
        while i >= 0: r.append(hex(va_of(i))); i = B.find(v, i + 1)
        print(h, r)
elif cmd == 'ref':
    for h in args:
        t = int(h, 16)
        for a in range(t - 1024, t, 2):
            w = u16(a)
            if w >> 12 == 0xD and (a & ~3) + 4 + (w & 0xff) * 4 == t: print(h, '<-', hex(a))
elif cmd == 'imm16':
    # один проход по коду: mov.w @(disp,PC),Rn = 0x9ndd, литерал по o + 4 + 2·disp
    want = {int(h, 16): [] for h in args}
    w = memoryview(B)[:CODE_END & ~1].cast('H')
    for k in range(len(w) - 2):
        x = w[k]
        if x >> 12 == 9:
            lit = k + 2 + (x & 0xff)
            if lit < len(w) and w[lit] in want: want[w[lit]].append(hex(2 * k + CODE))
    for h in args:
        r = want[int(h, 16)]; print(h, len(r), ' '.join(r))
