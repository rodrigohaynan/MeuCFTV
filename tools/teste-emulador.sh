#!/usr/bin/env bash
# Testa o app num Android de verdade (emulador): testes automáticos + abertura da versão final.
set -u
PKG=com.rodrigohaynan.meucftv
mkdir -p telas
fail=0
error() { echo "::error::$1"; fail=1; }

shot() { adb exec-out screencap -p > "telas/$1.png"; }
# Toca no texto que aparece na tela (rola até achar).
tap() {
  for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    pos=$(adb exec-out cat /sdcard/ui.xml | python3 -c '
import re,sys
t=sys.argv[1]
found=[]
for m in re.finditer(r"<node [^>]*>", sys.stdin.read()):
    n=m.group(0)
    txt=re.search(r"\btext=\"([^\"]*)\"", n).group(1)
    a=list(map(int,re.findall(r"\d+", re.search(r"bounds=\"([^\"]*)\"", n).group(1))))
    if t in txt and a[3]-a[1] > 10: found.append((txt!=t, (a[0]+a[2])//2, (a[1]+a[3])//2))
if found: print(*sorted(found, key=lambda f: f[0])[0][1:])
' "$1")
    if [ -n "$pos" ]; then adb shell input tap $pos; sleep 2; return 0; fi
    adb shell input swipe 540 1500 540 900 300; sleep 1
  done
  echo "nao achei na tela: $1"; return 1
}

# Liga a primeira chave (Switch) da tela: "Usar este celular como câmera".
tap_switch() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  pos=$(adb exec-out cat /sdcard/ui.xml | python3 -c '
import re,sys
for m in re.finditer(r"<node [^>]*checkable=\"true\"[^>]*>", sys.stdin.read()):
    a=list(map(int,re.findall(r"\d+", re.search(r"bounds=\"([^\"]*)\"", m.group(0)).group(1))))
    print((a[0]+a[2])//2,(a[1]+a[3])//2); break
')
  [ -n "$pos" ] || { echo "sem chave na tela"; return 1; }
  adb shell input tap $pos; sleep 2
}

echo "== Testes no aparelho"
adb install -r -g dist/teste-app.apk && adb install -r -g dist/teste-runner.apk || error "nao instalou o app de teste"
adb logcat -c
adb shell am instrument -w -r $PKG.test/androidx.test.runner.AndroidJUnitRunner | tee telas/instrumentacao.txt
if ! grep -q "^OK (" telas/instrumentacao.txt; then
  error "testes no aparelho falharam"
  grep -E "INSTRUMENTATION_STATUS: stack=|Error|Exception|at com.rodrigo" telas/instrumentacao.txt | head -20 | while IFS= read -r l; do echo "::error::$l"; done
fi
adb logcat -d > telas/log-testes.txt
adb uninstall $PKG.test >/dev/null; adb uninstall $PKG >/dev/null

echo "== Versao final (release)"
adb install -g dist/MeuCFTV.apk || error "a versao final nao instalou"
adb logcat -c
adb shell am start -W -n $PKG/.MainActivity
sleep 6; shot 1-inicio
tap_switch; shot 2-a-chave
tap "Salvar"; sleep 2
tap "Ligar a câmera e mostrar"
sleep 6; shot 2-b-pedido
# Pedido de "sem restrição de bateria" do Android, se aparecer.
adb exec-out uiautomator dump /dev/tty 2>/dev/null | grep -qi "battery" && adb shell input keyevent BACK
adb shell am start -n $PKG/.MainActivity; sleep 20; shot 2-camera
tap "Ao vivo" ; sleep 20; shot 3-aovivo
tap "Luz"; sleep 4; shot 3-b-luz
tap "Gravações"; sleep 4; shot 4-gravacoes
tap "Configurações"; sleep 3; shot 5-config
# Minimiza e volta (o video precisa parar e voltar sem erro).
tap "Ao vivo"; sleep 5
adb shell input keyevent HOME; sleep 5
adb shell am start -W -n $PKG/.MainActivity; sleep 15; shot 6-voltou
adb shell dumpsys activity services $PKG | grep -E "ServiceRecord|isForeground" | head
adb shell pidof $PKG || error "o app fechou"
adb shell dumpsys activity services $PKG | grep -q "HubService" || error "o Hub nao ficou ligado"
adb logcat -d > telas/log-release.txt
if grep -E "FATAL EXCEPTION|Fatal signal|ANR in $PKG" telas/log-release.txt; then
  error "o app travou na versao final"
  grep -A12 "FATAL EXCEPTION" telas/log-release.txt | head -30 | while IFS= read -r l; do echo "::error::$l"; done
fi
exit $fail
