#!/bin/ksh
# Проба состояния MMI вне SSD: флеш (/HBpersistence, /mnt/efs-persist,
# /mnt/persistence, /mnt/hmisql), NOBSS (/dev/nvram/*) и временное в ОЗУ
# (/tmp, /dev/shmem, /var, /hbsystem).
# Только чтение: списки и копии на карту, на машине ничего не пишется,
# своих процессов и служб не запускается (кроме showScreen для экрана;
# он копируется в /tmp — поэтому сам попадает и в копию /tmp).
# Каждый запуск — свой каталог var/tmpprobe/run_N, прошлые не затираются.
# На машине нет grep и sed. Чтения, которые могут заблокироваться, — под guard.

SDPATH="${1:-${0%/*}}"
# Трасса в корень карты: 02.12 на карте остался .started, а var/ и .done
# пропали при показанном «готово» — видеть, какие шаги прошли и куда писали.
exec 2>>"${SDPATH}/.trace"
set -x
# 03.12 по трассе: `mkdir -p` на машине падает на первом же компоненте
# («mkdir: /mnt: Function not implemented») и не создаёт ничего — отсюда
# пропавший var/ 02.12. Каталоги — по одному, родитель уже есть. `sync` на
# машине нет («sync: not found») — пустая замена, чтобы не сорить в трассе.
mkd() { [ -d "$1" ] || mkdir "$1"; }
type sync >/dev/null 2>&1 || sync() { :; }
mkd "${SDPATH}/var"
mkd "${SDPATH}/var/tmpprobe"
n=1
while [ -d "${SDPATH}/var/tmpprobe/run_$n" ] ; do n=$((n+1)) ; done
OUT="${SDPATH}/var/tmpprobe/run_$n"
mkd "${OUT}"
echo started > "${SDPATH}/.started"
rm -f "${SDPATH}/.done"
{ echo "== SDPATH=$SDPATH OUT=$OUT pwd=$(pwd)"; ls -la "${SDPATH}" "${SDPATH}/var/tmpprobe"; mount; } >> "${SDPATH}/.trace" 2>&1
sync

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

# Повторные снимки журнала в фоне, 18 раз по 20 с (6 мин): 04.12 образ висит
# на 13 %, затем на 24 %, и через ~5 мин MMI перезагружается — видеть, что
# навигация пишет в журнал по ходу зависания. Только чтение (sloginfo).
( i=1; while [ $i -le 18 ]; do sleep 20; sloginfo > "${OUT}/syslog_t$i.txt" 2>&1; sync; i=$((i+1)); done ) &

# ---------- постоянное состояние вне SSD — главное, первым ----------
# Что переживает снос раздела навигации и замену диска: флеш /HBpersistence
# (navi/nobss/AUDIMMI3G.swap, lvm, DataPST.db, syslog, core), /mnt/efs-persist,
# /mnt/persistence (core от dumper), /mnt/hmisql и NOBSS /dev/nvram/* — там же
# кэш каталогов контейнеров CDM (docs/firmware.md, «CDM: кэш каталогов…»).
# (tr, sed, grep, dd, head на машине нет — имена каталогов парами)
for p in hbp:/HBpersistence efspersist:/mnt/efs-persist persistence:/mnt/persistence hmisql:/mnt/hmisql ; do
  nm=${p%%:*}; d=${p#*:}
  guard 30 "${OUT}/ls_${nm}.txt" ls -laR "$d"
  guard 30 "${OUT}/du_${nm}.txt" du -k "$d"
  mkd "${OUT}/copy_${nm}"
  guard 300 "${OUT}/copy_${nm}.log" cp -R "$d/." "${OUT}/copy_${nm}/"
done
# NOBSS — устройства, а не файлы: побайтно через cat, каждое под сторожем
guard 15 "${OUT}/ls_dev_nvram.txt" ls -la /dev/nvram
mkd "${OUT}/nvram"
for f in /dev/nvram/* ; do
  [ -e "$f" ] || continue
  b=${f##*/}
  guard 120 "${OUT}/nvram/$b.log" ksh -c "cat '$f' > '${OUT}/nvram/$b.bin'"
done

# ---------- временное в ОЗУ: сначала размеры, потом копии ----------
for p in tmp:/tmp shmem:/dev/shmem var:/var hbsystem:/hbsystem ; do
  nm=${p%%:*}; d=${p#*:}
  guard 20 "${OUT}/ls_${nm}.txt" ls -laR "$d"
  guard 20 "${OUT}/du_${nm}.txt" du -k "$d"
done

# /dev/shmem — объекты общей памяти; копия читает их содержимое как файлы.
for p in tmp:/tmp shmem:/dev/shmem var:/var ; do
  nm=${p%%:*}; d=${p#*:}
  mkd "${OUT}/copy_${nm}"
  guard 60 "${OUT}/copy_${nm}.log" cp -R "$d/." "${OUT}/copy_${nm}/"
done
# /hbsystem — виртуальные файлы служб; на заклиненной машине чтение блокируется,
# поэтому копируем только мелкие известные узлы, каждый под своим сторожем.
mkd "${OUT}/hbsystem_navi"
for f in dbglvl 0 g p ; do
  guard 5 "${OUT}/hbsystem_navi/$f.txt" cat "/hbsystem/multicore/navi/$f"
done

# ---------- ГОТОВО до любых обращений к /mnt/nav ----------
sync
echo done > "${SDPATH}/.done"
rm -f "${SDPATH}/.started"
{ echo "== done"; ls -la "${SDPATH}" "${OUT}"; } >> "${SDPATH}/.trace" 2>&1
sync
[ -n "$SHOWPID" ] && kill $SHOWPID 2>/dev/null
sleep 1
[ -x /tmp/showScreen ] && [ -f "${SDPATH}/lib/done.png" ] && /tmp/showScreen "${SDPATH}/lib/done.png" &

# ---------- рискованное: раздел навигации, после .done, под сторожем 8 с ----------
guard 8 "${OUT}/mount.txt" mount
guard 8 "${OUT}/ls_mnt_nav.txt" ls -laR /mnt/nav
