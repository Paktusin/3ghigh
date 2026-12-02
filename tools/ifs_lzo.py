"""Распаковка сжатого QNX IFS (ifs-root.ifs) на чистом Python, без gcc и libucl.

Порт MMI3G-Toolkit-main/tools/qnx_ifs_decompress.c, только LZO1X (у 5.8 DQ
flags1=0x09, сжатие 2 = LZO). Нужен там, где inflate_ifs.py не собирает свой
C-распаковщик (Windows). Файлы из распакованного образа достаёт
extract_qnx_ifs.py тулкита (он на чистом Python) — ключ --extract вызывает его.
Порядок — docs/tools.md, «Распаковка прошивки на Windows».

usage: ifs_lzo.py <in.ifs> <out.ifs> [--extract DIR]"""
import os
import struct
import subprocess
import sys

EXTRACTOR = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..',
                         'MMI3G-Toolkit-main', 'tools', 'extract_qnx_ifs.py')


def lzo1x(src, out):
    """Дописать в out распакованный кусок src (lzo1x_decompress, как в minilzo)."""
    base = len(out)
    ip = 0

    def run_len(extra):
        nonlocal ip
        t = 0
        while src[ip] == 0:
            t += 255
            ip += 1
        t += extra + src[ip]
        ip += 1
        return t

    def copy(dist, ln):
        start = len(out) - dist
        if start < base:
            raise ValueError('lookbehind overrun')
        if dist >= ln:
            out.extend(out[start:start + ln])
        else:  # перекрытие: повтор последних dist байт
            out.extend((out[start:] * (ln // dist + 1))[:ln])

    state = 0
    if src[0] > 17:
        t = src[0] - 17
        out.extend(src[1:1 + t])
        ip = 1 + t
        state = min(t, 4)
    while True:
        t = src[ip]
        ip += 1
        if t < 16:
            if state == 0:  # серия литералов
                if t == 0:
                    t = run_len(15)
                t += 3
                out.extend(src[ip:ip + t])
                ip += t
                state = 4
                continue
            far = state == 4  # после серии — 3 байта издалека, иначе 2 вблизи
            copy(1 + (t >> 2) + (src[ip] << 2) + (0x800 if far else 0), 3 if far else 2)
            ip += 1
            nxt = t & 3
        elif t >= 64:
            copy(1 + ((t >> 2) & 7) + (src[ip] << 3), (t >> 5) + 1)
            ip += 1
            nxt = t & 3
        else:
            ln = (t & 31 if t >= 32 else t & 7) + 2
            if ln == 2:
                ln = run_len(31 if t >= 32 else 7) + 2
            v = src[ip] | (src[ip + 1] << 8)
            ip += 2
            nxt = v & 3
            if t >= 32:
                dist = 1 + (v >> 2)
            else:
                dist = ((t & 8) << 11) + (v >> 2)
                if dist == 0:
                    return  # конец потока
                dist += 0x4000
            copy(dist, ln)
        out.extend(src[ip:ip + nxt])  # 0–3 литерала после совпадения
        ip += nxt
        state = nxt


def main(inp, outp):
    data = memoryview(open(inp, 'rb').read())
    flags1 = data[6]
    ctype = (flags1 & 0x1c) >> 2
    startup_size = struct.unpack_from('<I', data, 0x20)[0]
    imagefs_size = struct.unpack_from('<I', data, 0x2c)[0]
    print(f'flags1=0x{flags1:02x} comp={ctype} startup_size=0x{startup_size:x} imagefs_size=0x{imagefs_size:x}')
    if ctype != 2:
        sys.exit('only LZO (2) supported')
    res = bytearray(data[:startup_size])
    p = startup_size
    chunks = 0
    while True:
        clen = (data[p] << 8) | data[p + 1]
        p += 2
        if clen == 0:
            break
        lzo1x(data[p:p + clen], res)
        p += clen
        chunks += 1
    print(f'{chunks} chunks -> {len(res) - startup_size} bytes (header imagefs_size {imagefs_size})')
    with open(outp, 'wb') as f:
        f.write(res)


if __name__ == '__main__':
    args = sys.argv[1:]
    dst = None
    if '--extract' in args:
        i = args.index('--extract')
        dst = args[i + 1]
        del args[i:i + 2]
    main(args[0], args[1])
    if dst:
        sys.exit(subprocess.call([sys.executable, '-I', EXTRACTOR, args[1], dst]))
