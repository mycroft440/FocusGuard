#!/usr/bin/env bash
# Teste de ponta a ponta do menu de energia protegido, num emulador com o System UI
# do Android.
#
# 1. Instala o app, liga o serviço de acessibilidade e cria um bloqueio por tempo
#    ativo (é com ele que a proteção do menu fica de prontidão).
# 2. Abre a cortina e a tela de bloqueio com notificações que citam as ações
#    ("Restart now", "Turn off", "Reiniciar", "Desligar"): a proteção não pode abrir
#    sozinha. Roda com a versão anterior da detecção (controle) e com a atual.
# 3. Abre o menu de energia segurando o botão de ligar: a proteção precisa cobrir o
#    menu nativo.
# 4. Toca em Emergência, Reiniciar e Desligar na proteção e confere se o Android
#    executa cada uma (discador de emergência, reinício e desligamento).
# 5. Liberação do menu do sistema (o que acontece quando o aparelho não aceita o toque
#    encaminhado, forçado aqui por um arquivo que só a versão de depuração lê): a
#    proteção sai da frente e volta sozinha no fim do prazo; segurar Desligar no menu
#    liberado (o pedido de Modo Seguro) é coberto e fechado; tocar no Reiniciar nativo
#    reinicia.
#
# Resultados, capturas de tela e logs ficam em power-menu-e2e/.
set -u

OUT="power-menu-e2e"
mkdir -p "$OUT"
RESULTS="$OUT/results.txt"
: > "$RESULTS"
PKG="com.focusguard.v2.debug"
SVC="$PKG/com.focusguard.service.BlockingAccessibilityService"
DB="/data/data/$PKG/databases/focusguard_database"
PASS_THROUGH_FLAG="/data/data/$PKG/files/e2e_power_menu_pass_through"

log() { echo "$*" | tee -a "$RESULTS"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true; }
dump_windows() { adb shell dumpsys window windows > "$OUT/$1-windows.txt" 2>/dev/null || true; }

# VISIVEL, OCULTA ou AUSENTE: estado da janela da proteção do menu de energia.
overlay_state() {
    adb shell dumpsys window windows 2>/dev/null | tr -d '\r' | python3 -c '
import sys
text = sys.stdin.read()
marker = "FocusGuardProtectedPowerMenu}"
index = text.find(marker)
if index < 0:
    print("AUSENTE")
    sys.exit()
block = text[index:index + 4000]
attrs = next((line for line in block.splitlines() if "mAttrs=" in line), "")
hidden = "alpha=0.0" in attrs or " NOT_TOUCHABLE" in attrs
print("OCULTA" if hidden else "VISIVEL")
'
}

# Registros do menu de energia (do app e do sistema) desde a última chamada.
power_logs() {
    log "  --- registros ($1) ---"
    adb logcat -d 2>/dev/null | tr -d '\r' \
        | grep -E "PowerMenu|ShutdownThread|GlobalActions|RestartAction|ShutdownAction|EmergencyDialer" \
        | tail -n 40 | sed 's/^/    /' | tee -a "$RESULTS"
    adb logcat -c >/dev/null 2>&1 || true
}

# Árvore do menu de energia nativo, como a acessibilidade a vê. O uiautomator
# suspende os outros serviços de acessibilidade enquanto lê; o do app volta depois.
dump_native_menu() {
    log "[atual] Árvore do menu de energia nativo"
    open_power_menu
    adb shell uiautomator dump /sdcard/native-menu.xml >/dev/null 2>&1
    adb pull /sdcard/native-menu.xml "$OUT/native-menu.xml" >/dev/null 2>&1
    python3 - "$OUT/native-menu.xml" <<'PY' | tee -a "$RESULTS"
import re, sys
try:
    xml = open(sys.argv[1], encoding="utf-8").read()
except OSError:
    print("    (sem árvore)")
    sys.exit()
for node in re.findall(r"<node [^>]*>", xml):
    attrs = dict(re.findall(r'(\w[\w-]*)="([^"]*)"', node))
    if attrs.get("package") != "com.android.systemui":
        continue
    text = attrs.get("text") or attrs.get("content-desc") or ""
    if not text and attrs.get("clickable") != "true":
        continue
    print("    {} '{}' {} clicável={} id={}".format(
        attrs.get("class", "").split(".")[-1], text, attrs.get("bounds"),
        attrs.get("clickable"), attrs.get("resource-id", "").split("/")[-1]))
PY
    adb shell input keyevent KEYCODE_BACK
    sleep 10
    go_home
    log "  proteção de prontidão de novo: $(overlay_state)"
}

focused_window() {
    adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep -m1 "mCurrentFocus" | sed 's/^ *//'
}

wait_boot() {
    adb wait-for-device
    for _ in $(seq 1 150); do
        if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
            return 0
        fi
        sleep 2
    done
    return 1
}

become_root() {
    adb root >/dev/null 2>&1 || true
    sleep 3
    wait_boot
}

# Toque no centro de um cartão da proteção, na posição que o próprio app registra
# quando a proteção aparece ("Proteção exibida: POWER_OFF=[l,t][r,b] ...").
#   $1 = POWER_OFF, RESTART, EMERGENCY, MEDICAL_INFO ou CANCEL
tap_card() {
    local card="$1"
    local center
    center="$(adb logcat -d 2>/dev/null | tr -d '\r' | grep "Proteção exibida:" | tail -n 1 \
        | python3 -c '
import re, sys
line = sys.stdin.read()
match = re.search(sys.argv[1] + r"=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", line)
if match:
    left, top, right, bottom = map(int, match.groups())
    print((left + right) // 2, (top + bottom) // 2)
' "$card")"
    if [ -z "$center" ]; then
        log "  FALHA do teste: a proteção não registrou onde fica o cartão $card"
        return 1
    fi
    log "  toque em ($center) no cartão $card"
    adb shell input tap $center
}

# Faz o toque nos cartões liberar o menu do sistema em vez de encaminhar o toque.
force_pass_through() {
    local owner
    owner="$(adb shell stat -c %u:%g "/data/data/$PKG" | tr -d '\r')"
    adb shell "mkdir -p /data/data/$PKG/files && touch $PASS_THROUGH_FLAG && chown $owner /data/data/$PKG/files $PASS_THROUGH_FLAG && restorecon -R /data/data/$PKG/files" >/dev/null 2>&1 || true
    log "  liberação forçada: $(adb shell "test -f $PASS_THROUGH_FLAG && echo ligada || echo desligada" | tr -d '\r')"
}

clear_pass_through() {
    adb shell rm -f "$PASS_THROUGH_FLAG" >/dev/null 2>&1 || true
}

# Centro do botão nativo que o app registrou ao liberar o menu do sistema
# ("Menu do sistema liberado: RESTART=[l,t][r,b]").
released_center() {
    adb logcat -d 2>/dev/null | tr -d '\r' | grep "Menu do sistema liberado: $1=" | tail -n 1 \
        | python3 -c '
import re, sys
match = re.search(r"=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", sys.stdin.read())
if match:
    left, top, right, bottom = map(int, match.groups())
    if right > left and bottom > top:
        print((left + right) // 2, (top + bottom) // 2)
'
}

banner_present() {
    if adb shell dumpsys window windows 2>/dev/null | grep -q "FocusGuardPowerMenuPassThrough"; then
        echo "sim"
    else
        echo "nao"
    fi
}

app_logged() {
    if adb logcat -d 2>/dev/null | tr -d '\r' | grep -q "$1"; then echo "sim"; else echo "nao"; fi
}

uptime_seconds() {
    adb shell cut -d. -f1 /proc/uptime 2>/dev/null | tr -d '\r'
}

# Espera o aparelho reiniciar (o uptime volta a contar) e o prepara de novo.
#   $1 = uptime antes do toque; $2 = prefixo das capturas
wait_restart_and_rearm() {
    local uptime_before="$1"
    local restarted="nao"
    for _ in $(seq 1 30); do
        sleep 2
        local uptime_now
        uptime_now="$(uptime_seconds)"
        if [ -z "$uptime_now" ] || [ "$uptime_now" -lt "$uptime_before" ] 2>/dev/null; then
            restarted="sim"
            break
        fi
    done
    if [ "$restarted" = "nao" ]; then
        return 1
    fi
    wait_boot || log "  o aparelho não terminou de ligar"
    become_root
    sleep 15
    adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
    go_home
    shot "$2-depois-de-reiniciar"
    log "  depois de religar: proteção=$(overlay_state)"
    return 0
}

open_power_menu() {
    # O app do Google troca o segurar do botão para o Assistente quando termina de
    # iniciar: a configuração é refeita antes de cada abertura.
    adb shell settings put global power_button_long_press 1 >/dev/null 2>&1 || true
    if focused_window | grep -q "googlequicksearchbox"; then
        go_home
    fi
    adb shell input keyevent --longpress KEYCODE_POWER
    sleep 3
    if focused_window | grep -q "googlequicksearchbox"; then
        log "  (o Assistente abriu no lugar do menu; tentando de novo)"
        go_home
        adb shell settings put global power_button_long_press 1 >/dev/null 2>&1 || true
        sleep 2
        adb shell input keyevent --longpress KEYCODE_POWER
        sleep 3
    fi
    local waited=3
    while [ "$waited" -lt 20 ] && [ "$(overlay_state)" != "VISIVEL" ]; do
        sleep 1
        waited=$((waited + 1))
    done
    if [ "$waited" -gt 3 ]; then
        log "  (a proteção levou ${waited}s para aparecer)"
    fi
}

go_home() {
    adb shell input keyevent KEYCODE_HOME
    sleep 2
}

install_and_arm() {
    local apk="$1"
    log "Instalando $apk"
    adb install -r -g "$apk" >> "$RESULTS" 2>&1
    adb shell settings put secure enabled_accessibility_services "$SVC"
    adb shell settings put secure accessibility_enabled 1
    sleep 8
    if [ "${E2E_DEVICE_OWNER:-false}" = "true" ]; then
        log "  Device Owner: $(adb shell dpm set-device-owner "$PKG/com.focusguard.admin.FocusGuardDeviceAdminReceiver" 2>&1 | tr -d '\r' | tail -n 1)"
    fi
    if ! adb shell "test -f $DB"; then
        log "  banco ainda não existe; abrindo o app uma vez"
        adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
        sleep 8
        go_home
    fi
    local sessions
    sessions="$(adb shell "sqlite3 $DB 'SELECT count(*) FROM block_sessions WHERE isActive = 1;'" | tr -d '\r')"
    if [ "${sessions:-0}" = "0" ]; then
        local now_ms
        now_ms="$(( $(adb shell date +%s | tr -d '\r') * 1000 ))"
        adb shell "sqlite3 $DB \"INSERT INTO block_sessions (startTime, endTime, durationDays, isActive, blockedAppsCount, blockedWebsitesCount, createdAt, isRecurring, recurringStartHour, recurringStartMinute, recurringEndHour, recurringEndMinute, recurringDaysOfWeek, recurringDurationMonths, sessionType, isFixed24h, isBlockingEnabled, cancelableUntil) VALUES ($(( now_ms - 60000 )), $(( now_ms + 4 * 3600000 )), 0, 1, 1, 0, $now_ms, 0, 0, 0, 0, 0, '', 1, 'TIME', 1, 1, NULL); INSERT INTO session_app_cross_ref (sessionId, packageName) SELECT max(id), 'com.example.e2e.blocked' FROM block_sessions;\""
        local owner
        owner="$(adb shell stat -c %u:%g "/data/data/$PKG" | tr -d '\r')"
        adb shell "chown $owner /data/data/$PKG/databases/*; restorecon -R /data/data/$PKG/databases" || true
        log "  bloqueio por tempo criado (4 h)"
    fi
    # Eventos de janela fazem o serviço reler o banco (a cada 5 s no máximo).
    go_home
    sleep 6
    go_home
    sleep 3
    local ready
    ready="$(overlay_state)"
    if [ "$ready" = "AUSENTE" ] && [ "$apk" = "e2e-apks/new.apk" ]; then
        # O serviço de acessibilidade não conectou (o framework ainda subia): religa.
        log "  serviço sem proteção de prontidão; religando a acessibilidade"
        adb shell settings put secure enabled_accessibility_services null
        sleep 3
        adb shell settings put secure enabled_accessibility_services "$SVC"
        adb shell settings put secure accessibility_enabled 1
        sleep 8
        go_home
        sleep 6
        go_home
        sleep 3
        ready="$(overlay_state)"
    fi
    log "  proteção do menu de prontidão: $ready"
}

post_notifications() {
    adb shell cmd notification post -t "'System update'" e2e_update "'Restart now'" >> "$RESULTS" 2>&1
    adb shell cmd notification post -t Hotspot e2e_hotspot "'Turn off'" >> "$RESULTS" 2>&1
    adb shell cmd notification post -t "'Atualização'" e2e_update_pt Reiniciar >> "$RESULTS" 2>&1
    adb shell cmd notification post -t "'Ponto de acesso'" e2e_hotspot_pt Desligar >> "$RESULTS" 2>&1
    sleep 2
    log "  notificações de teste na lista: $(adb shell dumpsys notification --noredact | grep -c 'pkg=com.android.shell' | tr -d '\r')"
}

# A proteção não pode abrir sem o menu de energia na tela.
false_positive_round() {
    local label="$1"
    log "[$label] Cortina de notificações com textos que citam as ações"
    post_notifications
    adb shell cmd statusbar expand-notifications
    sleep 3
    local in_shade_first in_shade_later
    in_shade_first="$(overlay_state)"
    # Fica aberta além de uma virada de minuto do relógio da barra de status.
    sleep 62
    in_shade_later="$(overlay_state)"
    shot "$label-cortina"
    dump_windows "$label-cortina"
    log "  proteção com a cortina aberta: logo=$in_shade_first, depois de 1 min=$in_shade_later"
    adb shell cmd statusbar collapse
    sleep 2

    log "[$label] Tela de bloqueio com as mesmas notificações"
    adb shell input keyevent KEYCODE_SLEEP
    sleep 3
    adb shell input keyevent KEYCODE_WAKEUP
    sleep 4
    local on_lock
    on_lock="$(overlay_state)"
    shot "$label-tela-de-bloqueio"
    log "  proteção na tela de bloqueio: $on_lock"
    adb shell wm dismiss-keyguard >/dev/null 2>&1 || adb shell input keyevent 82
    sleep 2
    go_home
    adb shell cmd notification cancel e2e_update >/dev/null 2>&1 || true

    if [ "$in_shade_first" = "VISIVEL" ] || [ "$in_shade_later" = "VISIVEL" ] || [ "$on_lock" = "VISIVEL" ]; then
        log "  RESULTADO [$label]: a proteção ABRIU SOZINHA"
    else
        log "  RESULTADO [$label]: a proteção não abriu sozinha"
    fi
}

# O que o Android diz do serviço de acessibilidade quando a proteção não aparece.
diagnose_missing_shield() {
    adb logcat -d > "$OUT/logcat-protecao-ausente.txt" 2>/dev/null || true
    adb shell dumpsys accessibility > "$OUT/acessibilidade.txt" 2>/dev/null || true
    local pid
    pid="$(adb shell pidof "$PKG" | tr -d '\r')"
    log "  diagnóstico: processo do app=${pid:-nenhum}"
    log "  serviços ligados: $(tr -d '\r' < "$OUT/acessibilidade.txt" | grep -o 'BlockingAccessibilityService[^,}]*' | sort -u | head -n 3 | tr '\n' ' ')"
    tr -d '\r' < "$OUT/acessibilidade.txt" | grep -iE "Bound services|Enabled services|Binding services|crashed|isAccessibilityEnabled|service=.*focusguard" \
        | head -n 12 | sed 's/^/    /' | tee -a "$RESULTS"
    if [ -n "$pid" ]; then
        tr -d '\r' < "$OUT/logcat-protecao-ausente.txt" | grep " $pid " | grep -vE "CoreBackPreview|InputManager-JNI" \
            | tail -n 25 | sed 's/^/    /' | tee -a "$RESULTS"
    fi
    tr -d '\r' < "$OUT/logcat-protecao-ausente.txt" | grep -iE "AccessibilityManagerService|AccessibilityServiceConnection|FATAL|AndroidRuntime" \
        | tail -n 15 | sed 's/^/    /' | tee -a "$RESULTS"
}

shield_round() {
    log "[atual] Menu de energia aberto pelo botão de ligar"
    open_power_menu
    local state focus
    state="$(overlay_state)"
    focus="$(focused_window)"
    shot "atual-menu-de-energia"
    dump_windows "atual-menu-de-energia"
    log "  janela em foco: $focus"
    log "  proteção: $state"
    if [ "$state" = "VISIVEL" ]; then
        log "  RESULTADO: a proteção cobre o menu de energia"
    else
        log "  RESULTADO: FALHA, a proteção não apareceu sobre o menu"
        diagnose_missing_shield
    fi

    log "[atual] Cancelar na proteção"
    tap_card CANCEL
    sleep 3
    log "  depois de Cancelar: proteção=$(overlay_state), foco=$(focused_window)"
    shot "atual-depois-de-cancelar"
    power_logs "Cancelar"
    go_home
    adb shell input keyevent KEYCODE_BACK
    sleep 2
}

emergency_round() {
    log "[atual] Emergência"
    open_power_menu
    log "  proteção antes do toque: $(overlay_state)"
    shot "atual-emergencia-antes-do-toque"
    tap_card EMERGENCY
    sleep 1
    shot "atual-emergencia-logo-depois"
    sleep 4
    local focus
    focus="$(focused_window)"
    shot "atual-emergencia"
    log "  janela em foco depois do toque: $focus"
    log "  proteção depois do toque: $(overlay_state)"
    if echo "$focus" | grep -qi "emergency\|dialer\|safety"; then
        log "  RESULTADO: Emergência abriu o discador de emergência"
    else
        log "  RESULTADO: FALHA, Emergência não abriu o discador"
    fi
    power_logs "Emergência"
    go_home
    adb shell input keyevent KEYCODE_BACK
    go_home
}

# Sem toque no menu liberado, a proteção volta a cobri-lo no fim do prazo (15 s).
passthrough_expiry_round() {
    log "[atual] Liberação: o prazo acaba e a proteção volta"
    adb logcat -c >/dev/null 2>&1 || true
    open_power_menu
    log "  proteção antes do toque: $(overlay_state)"
    tap_card POWER_OFF
    sleep 2
    local released banner
    released="$(overlay_state)"
    banner="$(banner_present)"
    shot "atual-liberacao"
    log "  liberado: proteção=$released, aviso no topo=$banner, botão nativo=$(released_center POWER_OFF)"
    sleep 16
    local back
    back="$(overlay_state)"
    shot "atual-liberacao-expirou"
    log "  depois do prazo: proteção=$back, aviso no topo=$(banner_present)"
    if [ "$released" = "OCULTA" ] && [ "$banner" = "sim" ] && [ "$back" = "VISIVEL" ]; then
        log "  RESULTADO: a liberação abre o menu do sistema e a proteção volta no fim do prazo"
    else
        log "  RESULTADO: FALHA na liberação (liberado=$released, aviso=$banner, depois=$back)"
    fi
    tap_card CANCEL
    sleep 3
    power_logs "Liberação"
    go_home
}

# Segurar Desligar no menu liberado pede o Modo Seguro: a vigia cobre e fecha o pedido.
passthrough_safe_mode_round() {
    log "[atual] Liberação: segurar Desligar (pedido de Modo Seguro)"
    adb logcat -c >/dev/null 2>&1 || true
    open_power_menu
    tap_card POWER_OFF
    sleep 2
    local center
    center="$(released_center POWER_OFF)"
    log "  liberado: proteção=$(overlay_state), botão nativo Desligar=($center)"
    if [ -z "$center" ]; then
        log "  RESULTADO: FALHA do teste, o app não registrou o botão nativo Desligar"
        power_logs "Modo Seguro"
        go_home
        return
    fi
    local uptime_before
    uptime_before="$(uptime_seconds)"
    adb shell input swipe $center $center 3000
    sleep 1
    shot "atual-modo-seguro-logo-depois"
    sleep 3
    shot "atual-modo-seguro"
    local blocked state
    blocked="$(app_logged "Pedido de Modo Seguro coberto e fechado")"
    state="$(overlay_state)"
    log "  pedido coberto e fechado pelo app: $blocked, proteção: $state, foco: $(focused_window)"
    local uptime_now
    uptime_now="$(uptime_seconds)"
    if [ -n "$uptime_now" ] && [ "$uptime_now" -lt "$uptime_before" ] 2>/dev/null; then
        log "  RESULTADO: FALHA, o aparelho reiniciou (Modo Seguro?)"
        power_logs "Modo Seguro"
        wait_restart_and_rearm 999999 "atual-modo-seguro" || true
        return
    fi
    if [ "$blocked" = "sim" ]; then
        log "  RESULTADO: o pedido de Modo Seguro foi coberto e fechado"
    elif [ "${E2E_DEVICE_OWNER:-false}" = "true" ]; then
        log "  RESULTADO: sem pedido de Modo Seguro (o Device Owner já o proíbe)"
    else
        log "  RESULTADO: FALHA, o pedido de Modo Seguro não foi coberto"
    fi
    power_logs "Modo Seguro"
    # Fecha o que tiver sobrado sem confirmar nada.
    adb shell input keyevent KEYCODE_BACK
    sleep 2
    adb shell input keyevent KEYCODE_BACK
    sleep 6
    go_home
}

# Tocar no Reiniciar nativo do menu liberado reinicia.
passthrough_restart_round() {
    log "[atual] Liberação: tocar no Reiniciar do sistema"
    adb logcat -c >/dev/null 2>&1 || true
    open_power_menu
    tap_card RESTART
    sleep 2
    local center
    center="$(released_center RESTART)"
    log "  liberado: proteção=$(overlay_state), botão nativo Reiniciar=($center)"
    if [ -z "$center" ]; then
        log "  RESULTADO: FALHA do teste, o app não registrou o botão nativo Reiniciar"
        power_logs "Reiniciar liberado"
        go_home
        return
    fi
    local uptime_before
    uptime_before="$(uptime_seconds)"
    adb logcat -d > "$OUT/logcat-reiniciar-liberado.txt" 2>/dev/null || true
    adb shell input tap $center
    if wait_restart_and_rearm "$uptime_before" "atual-reiniciar-liberado"; then
        log "  RESULTADO: o Reiniciar do sistema, tocado na liberação, reiniciou"
    else
        shot "atual-reiniciar-liberado-falhou"
        log "  RESULTADO: FALHA, o aparelho não reiniciou pela liberação"
        power_logs "Reiniciar liberado"
        go_home
    fi
}

restart_round() {
    log "[atual] Reiniciar"
    open_power_menu
    log "  proteção antes do toque: $(overlay_state)"
    shot "atual-reiniciar-antes-do-toque"
    local uptime_before
    uptime_before="$(adb shell cut -d. -f1 /proc/uptime | tr -d '\r')"
    tap_card RESTART
    sleep 1
    shot "atual-reiniciar-logo-depois"
    local restarted="nao"
    for _ in $(seq 1 30); do
        sleep 2
        local uptime_now
        uptime_now="$(adb shell cut -d. -f1 /proc/uptime 2>/dev/null | tr -d '\r')"
        if [ -z "$uptime_now" ] || [ "$uptime_now" -lt "$uptime_before" ] 2>/dev/null; then
            restarted="sim"
            break
        fi
    done
    if [ "$restarted" = "nao" ]; then
        shot "atual-reiniciar-falhou"
        log "  proteção depois do toque: $(overlay_state), foco: $(focused_window)"
        log "  RESULTADO: FALHA, o aparelho não reiniciou"
        power_logs "Reiniciar"
        go_home
        return
    fi
    log "  RESULTADO: o aparelho reiniciou"
    wait_boot || log "  o aparelho não terminou de ligar"
    become_root
    sleep 15
    adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
    go_home
    shot "atual-depois-de-reiniciar"
    log "  depois de religar: proteção=$(overlay_state)"
}

power_off_round() {
    log "[atual] Desligar"
    open_power_menu
    log "  proteção antes do toque: $(overlay_state)"
    shot "atual-desligar-antes-do-toque"
    tap_card POWER_OFF
    sleep 1
    shot "atual-desligar-logo-depois"
    local off="nao"
    for _ in $(seq 1 30); do
        sleep 2
        if ! adb shell true >/dev/null 2>&1; then
            off="sim"
            break
        fi
    done
    if [ "$off" = "sim" ]; then
        log "  RESULTADO: o aparelho desligou"
    else
        shot "atual-desligar-falhou"
        log "  proteção depois do toque: $(overlay_state), foco: $(focused_window)"
        log "  RESULTADO: FALHA, o aparelho não desligou"
        power_logs "Desligar"
    fi
}

# Preparação do aparelho para o teste:
# - segurar o botão de ligar abre o menu de energia (o padrão do Google é o Assistente);
# - tela de bloqueio ligada (deslizar), para ela aparecer ao acender a tela;
# - o shell pode postar notificações (o Android 13+ pede a permissão).
prepare_device() {
    # A troca de idioma reinicia o framework logo depois do boot (sys.boot_completed
    # continua 1): espera a tela inicial voltar a ter o foco.
    sleep 10
    for _ in $(seq 1 60); do
        if adb shell settings get global power_button_long_press >/dev/null 2>&1 &&
            focused_window | grep -qi "launcher"; then
            break
        fi
        adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
        sleep 2
    done
    log "Tela em foco antes do teste: $(focused_window)"
    sleep 5
    adb shell settings put global window_animation_scale 0 >/dev/null 2>&1 || true
    adb shell settings put global transition_animation_scale 0 >/dev/null 2>&1 || true
    adb shell settings put global animator_duration_scale 0 >/dev/null 2>&1 || true
    adb shell settings put global power_button_long_press 1
    adb shell locksettings set-disabled false >/dev/null 2>&1 || true
    adb shell pm grant com.android.shell android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
    adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
}

become_root
prepare_device
log "Aparelho: $(adb shell getprop ro.product.model | tr -d '\r'), Android $(adb shell getprop ro.build.version.release | tr -d '\r')"
log "Botão de ligar segurado: $(adb shell settings get global power_button_long_press | tr -d '\r') (1 = menu de energia)"
log "Idioma: $(adb shell getprop persist.sys.locale | tr -d '\r') $(adb shell getprop ro.product.locale | tr -d '\r'), Device Owner pedido: ${E2E_DEVICE_OWNER:-false}"

install_and_arm "e2e-apks/old.apk"
false_positive_round "anterior"

install_and_arm "e2e-apks/new.apk"
false_positive_round "atual"
adb logcat -c >/dev/null 2>&1 || true
shield_round
# dump_native_menu fica fora: o uiautomator suspende os outros serviços de
# acessibilidade e, no Android 16, o do app deixava de receber eventos depois.
emergency_round

force_pass_through
passthrough_expiry_round
passthrough_safe_mode_round
passthrough_restart_round
clear_pass_through
adb logcat -c >/dev/null 2>&1 || true

adb logcat -d > "$OUT/logcat-antes-de-reiniciar.txt" 2>/dev/null || true
restart_round
adb logcat -d > "$OUT/logcat-depois-de-reiniciar.txt" 2>/dev/null || true
power_off_round

log "Fim"
exit 0
