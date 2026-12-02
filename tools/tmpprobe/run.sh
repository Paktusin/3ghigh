#!/bin/ksh
# Проба временных каталогов в ОЗУ: /tmp, /dev/shmem, /var, /hbsystem.
# Только чтение: списки и копии на карту, на машине ничего не пишется,
# своих процессов и служб не запускается (кроме showScreen для экрана).
# Каждый запуск — свой каталог var/tmpprobe/run_N, прошлые не затираются.
# На машине нет grep и sed. Чтения, которые могут заблокироваться, — под guard.

SDPATH="${1:-${0%/*}}"
mkdir -p "${SDPATH}/var/tmpprobe"
n=1
while [ -d "${SDPATH}/var/tmpprobe/run_$n" ] ; do n=$((n+1)) ; done
OUT="${SDPATH}/var/tmpprobe/run_$n"
mkdir -p "${OUT}"
echo started > "${SDPATH}/.started"
rm -f "${SDPATH}/.done"

[ -f "${SDPATH}/bin/showScreen" ] && {
  cp "${SDPATH}/bin/showScreen" /tmp/showScreen 2>/dev/null
  chmod +x /tmp/showScreen 2>/dev/null
  [ -f "${SDPATH}/lib/running.png" ] && { /tmp/showScreen "${SDPATH}/lib/running.png" & SHOWPID=$! ; }
}

# guard <секунд> <файл> <команда…>: вывод в файл; не уложилась — убить и пометить
guard() {
  s=$1; f=$2; shift 2
  ( "$@" > "$f" 2>&1 ; echo "__ЗАВЕРШЕНО__" >> "$f" ) &
  p=$!; i=0
  while [ $i -lt $s ] && kill -0 $p 2>/dev/null ; do sleep 1; i=$((i+1)); done
  if kill -0 $p 2>/dev/null ; then
    kill -9 $p 2>/dev/null
    echo "__ЗАВИСЛО после ${s}с__" >> "$f"
  fi
  sync
}

# ---------- когда и в каком состоянии ----------
{ echo "run $n"; date; uname -a; } > "${OUT}/info.txt" 2>&1
sloginfo > "${OUT}/syslog_full.txt" 2>&1
pidin                     > "${OUT}/pidin_state.txt" 2>&1
pidin arg                 > "${OUT}/pidin_arg.txt"   2>&1
pidin mem                 > "${OUT}/pidin_mem.txt"   2>&1
pidin -p ndr fds              > "${OUT}/fds_ndr.txt"     2>&1
pidin -p MMI3GApplication fds > "${OUT}/fds_mmi3gapp.txt" 2>&1
guard 15 "${OUT}/df.txt" df -k
sync

# ---------- списки: сначала размеры, чтобы понять, что вообще там лежит ----------
# (tr, sed, grep, dd, head на машине нет — имена каталогов парами)
for p in tmp:/tmp shmem:/dev/shmem var:/var hbsystem:/hbsystem ; do
  nm=${p%%:*}; d=${p#*:}
  guard 20 "${OUT}/ls_${nm}.txt" ls -laR "$d"
  guard 20 "${OUT}/du_${nm}.txt" du -k "$d"
done

# ---------- копии файлов из ОЗУ ----------
# /dev/shmem — объекты общей памяти; копия читает их содержимое как файлы.
for p in tmp:/tmp shmem:/dev/shmem var:/var ; do
  nm=${p%%:*}; d=${p#*:}
  mkdir -p "${OUT}/copy_${nm}"
  guard 60 "${OUT}/copy_${nm}.log" cp -R "$d/." "${OUT}/copy_${nm}/"
done

# ---------- память процесса ndr ----------
# Штатный /usr/sbin/dumper (QNX 6.3 SP2): «-p pid — Dump specific process, then
# exit». Пишет ELF core со всеми сегментами и их адресами — открывается в Ghidra
# рядом с out/ifs/41/.../usr/bin/ndr (прошивка на машине та же, что в fw/).
# Ожидание (не проверено на машине): процесс на время записи придерживается
# через /proc и продолжает работу. Под сторожем 180 с.
NDRPID=`pidin -p ndr arg 2>/dev/null | while read a b ; do case "$a" in [0-9]*) echo "$a" ; break ;; esac ; done`
echo "ndr pid: '${NDRPID}'" > "${OUT}/ndr_pid.txt"
pidin -p ndr mmap > "${OUT}/ndr_mmap.txt" 2>&1
if [ -n "${NDRPID}" ] ; then
  mkdir -p "${OUT}/ndr_core"
  guard 180 "${OUT}/ndr_core.log" /usr/sbin/dumper -v -p "${NDRPID}" -d "${OUT}/ndr_core"
  # жив ли ndr после снимка
  pidin -p ndr > "${OUT}/ndr_after.txt" 2>&1
fi
# /hbsystem — виртуальные файлы служб; на заклиненной машине чтение блокируется,
# поэтому копируем только мелкие известные узлы, каждый под своим сторожем.
mkdir -p "${OUT}/hbsystem_navi"
for f in dbglvl 0 g p ; do
  guard 5 "${OUT}/hbsystem_navi/$f.txt" cat "/hbsystem/multicore/navi/$f"
done

# ---------- ГОТОВО до любых обращений к /mnt/nav ----------
sync
echo done > "${SDPATH}/.done"
rm -f "${SDPATH}/.started"
[ -n "$SHOWPID" ] && kill $SHOWPID 2>/dev/null
sleep 1
[ -x /tmp/showScreen ] && [ -f "${SDPATH}/lib/done.png" ] && /tmp/showScreen "${SDPATH}/lib/done.png" &

# ---------- рискованное: раздел навигации, после .done, под сторожем 8 с ----------
guard 8 "${OUT}/mount.txt" mount
guard 8 "${OUT}/ls_mnt_nav.txt" ls -laR /mnt/nav
