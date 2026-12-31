#!/usr/bin/env python3
"""KinoLel-Android: schneller Start (Lel 30.12.2026: „… möglichst wenig vom Server … Bei schlechter Internetverbindung lädt
die App sehr langsam“). Läuft nach applink_test.py, meldet sich einmal mit dem Hilfskonto an und wieder ab.

 1. nach der Installation: Oberfläche kommt schon beim ersten Start aus der App (APK)
 2. zweiter Start: fast nichts mehr von der Oberfläche vom Server, Hauptdatei nicht neu geladen
 3. langsames Netz (1 Mbit/s, 300 ms): Oberfläche sofort, Startseite in annehmbarer Zeit
 4. Server nicht erreichbar trotz Netz: Hinweis statt leerer Seite; danach von selbst wieder verbunden
Aufruf: python3 start_test.py <ausgabe-ordner>"""
import os
import sys

QUELLE = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'applink_test.py'), encoding='utf-8').read()
exec(QUELLE.split('\ndef loeschhinweis_test')[0])  # Hilfen: adb, sh, bild, merke, cdp_verbinden, warten, Anmeldefelder …

LOG = 'KinoLel-Oberfläche:'
START = f'{PAKET}/org.jellyfin.mobile.MainActivity'
OVERLAY_WEG = ("(function(){var e=document.getElementById('kinolel-lade');return (!e||e.classList.contains('kinolel-weg'))"
               "&&/#\\/home/.test(location.hash)&&!!document.querySelector('.homeSectionsContainer .card')})()")
# Dateien der Oberfläche, die wirklich über das Netz kamen (aus der App: keine Netz-Zeiten, transferSize 0/undefiniert)
MESSUNG = """(function(){var r=performance.getEntriesByType('resource'),w=[],b=0,m=0;
  r.forEach(function(e){var u=new URL(e.name);if(u.host!==location.host)return;
    if(u.pathname.indexOf('/web/')===0&&!/\\.json$/.test(u.pathname)&&e.transferSize>300){w.push(u.pathname);b+=e.transferSize;
      if(/main\\.jellyfin\\.bundle/.test(u.pathname))m++;}});
  return {netz:w.length,bytes:b,haupt:m,ladezeit:window.kinolelLadezeit||null,liste:w.slice(0,8)}})()"""


def protokoll():
    return [z[z.index(LOG):] for z in adb('logcat', '-d').splitlines() if LOG in z]


def starten(frist):
    """App kalt starten; Sekunden bis die Oberfläche (Ladebild von kinolel.de) und bis die Startseite steht"""
    sh(f'am force-stop {PAKET}')
    time.sleep(1)
    adb('logcat', '-c')
    t0 = time.time()
    adb('shell', 'am', 'start', '-W', '-n', START)
    cdp = cdp_verbinden(frist)
    if not cdp:
        return None, None, None
    warten(cdp, "!!document.getElementById('kinolel-lade')||!!window.ApiClient", frist)
    ober = time.time() - t0
    ok = warten(cdp, OVERLAY_WEG, frist)
    return cdp, round(ober, 1), round(time.time() - t0, 1) if ok else None


def sperre(an):
    """HTTPS im Emulator abweisen (gilt für WebView und App gleichermaßen; ein Proxy wirkte nur in der WebView)"""
    adb('root')
    adb('wait-for-device')
    for t in ('iptables', 'ip6tables'):
        sh(f'{t} -D OUTPUT -p tcp --dport 443 -j REJECT 2>/dev/null')
        sh(f'{t} -D OUTPUT -p udp --dport 443 -j REJECT 2>/dev/null')
        if an:
            for p in ('tcp', 'udp'):
                sh(f'{t} -I OUTPUT -p {p} --dport 443 -j REJECT')
    if an:
        print('gesperrt:', sh('iptables -S OUTPUT | grep 443').strip())


def anmelden(cdp):
    if not warten(cdp, "/^#\\/login/.test(location.hash) && !!document.querySelector('#txtManualName')", 60):
        return False
    for _ in range(3):
        if anmeldefelder_fuellen(cdp, BENUTZER, PW):
            time.sleep(0.5)
            cdp.js("document.querySelector('#loginPage .manualLoginForm button[type=submit]').click();true")
            if warten(cdp, OVERLAY_WEG, 60):
                return True
        time.sleep(3)
    anmeldefelder_leeren(cdp)
    return False


def ablauf():
    cdp = None
    try:
        sh(f'pm clear {PAKET}')
        for recht in ('BLUETOOTH_CONNECT', 'POST_NOTIFICATIONS'):
            sh(f'pm grant {PAKET} android.permission.{recht}')
        # 1. frisch installiert
        adb('logcat', '-c')
        adb('shell', 'am', 'start', '-W', '-n', START)
        cdp = cdp_verbinden()
        if not merke('Start: WebView erreichbar', cdp):
            return
        warten(cdp, "!!document.querySelector('#txtManualName')", 60)
        m = cdp.js(MESSUNG) or {}
        merke('Start frisch installiert: Oberfläche aus dem APK', m.get('netz', 99) <= 12 and not m.get('haupt'), m)
        if not PW:
            print('KINOLEL_TEST_PW fehlt – Rest übersprungen')
            return
        if not merke('Start: angemeldet', anmelden(cdp)):
            bild('start-anmeldung')
            return
        ende = time.time() + 90  # Nachladen beginnt 20 s nach dem Start
        while time.time() < ende and not any('für den nächsten Start abgelegt' in z for z in protokoll()):
            time.sleep(3)
        log = protokoll()
        merke('Start: fehlende Dateien danach abgelegt', any('für den nächsten Start abgelegt' in z for z in log), log[-4:])

        # 2. zweiter Start, normales Netz
        cdp, ober, fertig = starten(60)
        m = (cdp.js(MESSUNG) if cdp else None) or {}
        bild('start-2-normal')
        merke('Start 2: Startseite steht', fertig, {'oberflaeche_s': ober, 'startseite_s': fertig})
        merke('Start 2: Oberfläche nicht vom Server', m.get('netz', 99) <= 3 and not m.get('haupt'), m)

        # 3. langsames Netz
        for b in (('speed', '1000:1000'), ('delay', '300:300')):
            print('emu', b, adb('emu', 'network', *b).strip())
        tempo = cdp.js("(function(){var t=performance.now();return fetch('/web/main.jellyfin.bundle.js?messung='+t,{cache:'no-store'})"
                       ".then(function(r){return r.blob()}).then(function(b){return Math.round(b.size*8/(performance.now()-t))})})()")
        print('gemessen kbit/s:', tempo)
        cdp, ober, fertig = starten(90)
        bild('start-3-langsam')
        m = (cdp.js(MESSUNG) if cdp else None) or {}
        merke('Start 3 (langsames Netz): Startseite steht', fertig and fertig <= 45,
              {'kbit_s': tempo, 'oberflaeche_s': ober, 'startseite_s': fertig, **m})
        adb('emu', 'network', 'speed', 'full')
        adb('emu', 'network', 'delay', 'none')

        # 4. Netz da, Server nicht erreichbar (HTTPS abgewiesen) -> Hinweis; danach kommt die Startseite von selbst
        sperre(True)
        try:
            sh(f'am force-stop {PAKET}')
            time.sleep(3)
            adb('shell', 'am', 'start', '-W', '-n', START)
            xml, ende = '', time.time() + 180
            while time.time() < ende and 'nicht erreichbar' not in xml and 'cannot be reached' not in xml and 'nem érhető el' not in xml:
                time.sleep(3)
                xml = oberflaeche()
            bild('start-4-server-weg')
            merke('Server nicht erreichbar: Hinweis statt leerer Seite',
                  any(w in xml for w in ('nicht erreichbar', 'cannot be reached', 'nem érhető el')),
                  {'texte': re.findall(r'text="([^"]+)"', xml)[:6], 'log': protokoll()[-3:]})
        finally:
            sperre(False)
        # Die App baut die Seite neu auf: immer neu verbinden, die alte WebView verschwindet dabei
        da, ende = False, time.time() + 180
        while not da and time.time() < ende:
            cdp = cdp_verbinden(20)
            da = bool(cdp) and warten(cdp, OVERLAY_WEG, 8)
        merke('Server wieder da: App verbindet sich von selbst', da)
        bild('start-5-wieder-da')
    finally:
        sperre(False)
        if cdp:
            print('Abmelden:', cdp.js("(window.ApiClient&&ApiClient.accessToken()?ApiClient.logout():Promise.resolve())"
                                      ".then(function(){return 'ok'},function(){return 'Fehler'})"))


try:
    ablauf()
except Exception as e:  # noqa: BLE001
    merke('Ablauf', False, f'{type(e).__name__}: {e}')
absturz = adb('logcat', '-d', '-b', 'crash')
eigene = [z for z in absturz.splitlines() if re.search(r'Process: ' + re.escape(PAKET) + r'(, |$)', z)]
merke('App ohne Absturz (logcat crash)', not eigene, eigene[:3])
with open(os.path.join(AUS, 'ergebnis.json'), 'w', encoding='utf-8') as f:
    json.dump(ergebnis, f, ensure_ascii=False, indent=1, default=str)
with open(os.path.join(AUS, 'protokoll.txt'), 'w', encoding='utf-8') as f:
    f.write('\n'.join(protokoll()))
sys.exit(0)
