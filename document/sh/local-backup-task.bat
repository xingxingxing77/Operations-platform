@echo off
rem MallDev local backup wrapper - ASCII ONLY (Chinese in .bat hits the GBK trap)
rem Created by batch 287. Undo: schtasks /delete /tn MallDev-LocalBackup /f
F:\Git\bin\bash.exe -c "cd /e/java-agent/mall-dev && bash document/sh/local-backup.sh"
