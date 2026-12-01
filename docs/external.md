# Чужие проекты о MMI 3G (разобраны 01.12)

Клоны с GitHub лежат в корне репозитория (в git не входят). Почти всё в них —
про **3G+** (HN+/HN+R, K0942, P1001), а не про 3G High. Процессор тот же —
SH7785, QNX 6.3.2, — но адреса, процессы и форматы на High переносить только
после проверки по нашему `MMI3GApplication`. Ниже — пересказ отчётов
разведки, **сами утверждения на нашей прошивке не проверены**.

## Эмуляция

* Готовой нет ни в одном проекте. Дальше всех ушёл `audi-mmi3g-research`
  (только в истории git: `git show 9b9e85e:docs/simulator-status.md`):
  upstream QEMU (`ff1d2d19…`) + своя модель SH7785/Audi — **не опубликована**.
  На K0942 дошли до `io-display → MMI3GApplication` (`SetVideoMode 800×480`) и
  встали на `gf_dev_attach() failed` (нет `nMSDKIPC` от `io-media-nvidia` из
  EFS). HDD, `devb-eide`, LVM и навигация в эмуляторе не запускались.
* Вывод для нас: эмуляция всей системы — долгий путь без опоры. Короче —
  эмулировать отдельные функции чтения базы (p-code эмулятор Ghidra понимает
  SH4; unicorn SH4 не умеет).

## Инструменты

* `audi-mmi-3gplus/legacy/mmi3g-atlas/ifs_tool.py` — распаковка IFS Harman
  (подпись `0x00FF7EEB`, LZO1X), Rust-версия — `audi_mmi_studio/crates/mmi-formats/src/qnx_ifs.rs`.
* `audi-MMI-tools/tools/f3swalk.py` — распаковка EFS (F3S); сжатые UCL-файлы
  требуют `qnx_inflator.c` (в репо нет).
* `audi-MMI-tools/tools/DumpDecomp.java` — headless-декомпиляция SH4 с
  разрешением PIC-литералов; `audi-mmi-3gplus/ghidra_scripts/*.java` —
  decompile-grep, xrefs, таблицы указателей.
* Шифр `copie_scr.sh`: XOR-PRNG, seed `0x001be3ac`
  (`audi_mmi_studio/crates/mmi-formats/src/script_cipher.rs`).

## Прошивка (3G+, не проверено на High)

* Отладочные трассы HMI идут не в slog, а в HB-трассу (scope-файлы `.hbtc`);
  `MMI3GNavigation … --tp=/etc/DefaultScope.hbtc`.
* Падения: `dumper … -d /HBpersistence/core -d /mnt/persistence`, в slog —
  `run fault pid … ip 0x…`.
* Аппаратный сторож IOC перезапускает SH4 через 8 или 60 мин.
* На 3G+ навигация — отдельные процессы `NavCore`/`MMI3GNavigation`; на нашем
  High ядро навигации внутри `MMI3GApplication` (`fwmap/decomp/nav_core.c`).
* Установка (`vdev-logvolmgr`, 3G+): `check=qa,100,a,b,c` — a = MD5 первых
  100 КиБ, b = MD5 100 КиБ с `size/2`; CRC/MD5 проверяются только при
  установке, в работе — нет. «Все компоненты ОК» не говорит о содержимом.
* `CPNavDBChecker`: подпись → CRC → … → ожидание активации.
* Persistence во флеш (переживает замену диска): `/HBpersistence`,
  `/mnt/efs-persist`, `/mnt/hmisql`.
* Зелёное меню: `tb_intvalues` ns=4 key=4100 = 1 в `DataPST.db`; в settings
  есть пункт `HDD Nav DB` (что делает — не описано).

## Отвергнуто / не доверять

* `audi_mmi_studio`: описания GDB (`0xDEADBEEF`, страницы 544 б с CRC-16)
  противоречат побайтной проверке — проект в основном сгенерирован ИИ.
* «`.xah` — блок `ORTSNAMEN`» (`audi-mmi-3gplus`, база 3G+) противоречит
  нашему разбору `.xah` как индекса тайлов (`formats/xac.md`); принимать не
  стоит без сверки по коду High.
