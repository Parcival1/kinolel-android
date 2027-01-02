#!/usr/bin/env python3
"""KinoLel-Android: Live-TV im eigenen Player der App (Lel 01./02.01.2027: „links neben der Wiedergabezeile einen Live-Knopf …
wenn ich zurückspule, soll eine negative Zahl -1:23 da stehen, ansonsten keine“). Meldet sich mit dem Hilfskonto an und wieder ab.

 1. Sender einschalten: Leiste zeigt „Live“, keine Zeiten wie „00:58“ und „01:06“, Titel ohne Kanalnummer
 2. Zurückspulen (Doppeltipp und Ziehen am Balken) -> Abstand „-0:10“; Tipp auf „Live“ -> wieder live, ohne Zahl
 3. „Programm“: Sender mit laufender Sendung, Zurück schließt nur die Übersicht, Tipp wechselt den Sender
 4. Qualität: Auflösungen statt Mbit, Wechsel auf 432p kommt als 432p an
 5. Film: normale Leiste mit Zeiten
Aufruf: python3 live_test.py <ausgabe-ordner>   (braucht tesseract und Pillow)"""
import csv
import io
import os
import sys

from PIL import Image, ImageChops, ImageOps, ImageStat

HIER = os.path.dirname(os.path.abspath(__file__))
exec(open(os.path.join(HIER, 'applink_test.py'), encoding='utf-8').read().split('\ndef loeschhinweis_test')[0])
START = f'{PAKET}/org.jellyfin.mobile.MainActivity'
DICHTE = 1.75
LAEUFT = ("(async()=>{const a=ApiClient;const s=(await a.getSessions({deviceId:a.deviceId()}))||[];"
          "const x=s.find(v=>v.DeviceId===a.deviceId());return x&&x.NowPlayingItem?x.NowPlayingItem.Name:null})()")


def anmelden(cdp):
    for _ in range(3):
        if anmeldefelder_fuellen(cdp, BENUTZER, PW):
            time.sleep(0.5)
            cdp.js("document.querySelector('#loginPage .manualLoginForm button[type=submit]').click();true")
            if warten(cdp, "/#\\/home/.test(location.hash)&&!!document.querySelector('.homeSectionsContainer .card')", 60):
                return True
        time.sleep(3)
    anmeldefelder_leeren(cdp)
    return False


def warte(bedingung, frist):
    ende = time.time() + frist
    while time.time() < ende:
        if bedingung():
            return True
        time.sleep(1)
    return False


def foto(name):
    bild(name)
    return Image.open(os.path.join(AUS, name + '.png')).convert('RGB')


def worte(b, kasten, hell=True):
    """Texterkennung in einem Ausschnitt (Anteile links, oben, rechts, unten): [(Wort, x, y)] in Bildpunkten"""
    w, h = b.size
    k = (int(kasten[0] * w), int(kasten[1] * h), int(kasten[2] * w), int(kasten[3] * h))
    teil = ImageOps.grayscale(b.crop(k)).resize(((k[2] - k[0]) * 3, (k[3] - k[1]) * 3))
    if hell:  # weiße Schrift vor Bild: alles nicht Helle wird weiß, die Schrift schwarz
        teil = teil.point(lambda p: 0 if p > 205 else 255)
    puffer = io.BytesIO()
    teil.save(puffer, 'PNG')
    aus = subprocess.run(['tesseract', 'stdin', 'stdout', '--psm', '11', 'tsv'], input=puffer.getvalue(), capture_output=True).stdout.decode('utf-8', 'replace')
    liste = []
    for z in csv.DictReader(io.StringIO(aus), delimiter='\t', quoting=csv.QUOTE_NONE):
        if (z.get('text') or '').strip():
            liste.append((z['text'].strip(), k[0] + (int(z['left']) + int(z['width']) / 2) / 3, k[1] + (int(z['top']) + int(z['height']) / 2) / 3))
    return liste


def text(liste):
    return ' '.join(w for w, _, _ in liste)


def roter_punkt(b):
    """Mitte des roten Live-Punkts (#FF5C5C) in der unteren Bildhälfte, linkes Viertel"""
    w, h = b.size
    px = b.load()
    treffer = [(x, y) for y in range(h // 2, h) for x in range(0, w // 4)
               if px[x, y][0] > 240 and 75 < px[x, y][1] < 110 and 75 < px[x, y][2] < 110]
    if len(treffer) < 20:
        return None
    xs, ys = sorted(x for x, _ in treffer), sorted(y for _, y in treffer)
    return xs[len(xs) // 2], ys[len(ys) // 2]


def tipp(x, y):
    sh(f'input tap {int(x)} {int(y)}')


def leiste(name):
    """Leiste einblenden (erst warten, bis sie sicher weg ist) und sofort fotografieren"""
    time.sleep(3.5)
    w, h = groesse()
    tipp(w * 0.5, h * 0.28)
    time.sleep(0.6)
    return foto(name)


def groesse():
    b = Image.open(io.BytesIO(adb('exec-out', 'screencap', '-p', text=False)))
    return b.size


def meldungen():
    return [z.split('KinoLel Live-TV: ', 1)[1].strip() for z in adb('logcat', '-d').splitlines() if 'KinoLel Live-TV: ' in z]


def bewegt(name):
    werte = []
    for _ in range(5):
        bilder = []
        for teil in 'ab':
            b = ImageOps.grayscale(foto(f'{name}-{teil}'))
            w, h = b.size
            bilder.append(b.crop((int(w * .3), int(h * .35), int(w * .7), int(h * .6))))
            time.sleep(2)
        werte.append((round(ImageStat.Stat(ImageChops.difference(*bilder)).mean[0], 2), round(ImageStat.Stat(bilder[1]).stddev[0], 1)))
        if werte[-1][0] > 0.3 and werte[-1][1] > 3:
            return True, werte
    return False, werte


def unten(b):
    return worte(b, (0, 0.68, 1, 1))


def zeiten(liste):
    return re.findall(r'(?<![-\d:])\d{1,2}:\d\d(?![\d:])', text(liste))


def abstand(liste):
    m = re.search(r'[-–—]\s?(\d+):(\d\d)', text(liste))
    return int(m[1]) * 60 + int(m[2]) if m else None


def spiele(cdp, item):
    cdp.js("""(async()=>{const a=ApiClient;const s=(await a.getSessions({deviceId:a.deviceId()}))||[];
      const x=s.find(v=>v.DeviceId===a.deviceId());await a.sendPlayCommand(x.Id,{ItemIds:%s,PlayCommand:'PlayNow'});return true})()""" % json.dumps(item))


def ablauf():
    global DICHTE
    cdp = None
    try:
        sh('settings put global hide_error_dialogs 1')
        sh(f'pm clear {PAKET}')
        for recht in ('BLUETOOTH_CONNECT', 'POST_NOTIFICATIONS'):
            sh(f'pm grant {PAKET} android.permission.{recht}')
        sh(f'cmd locale set-app-locales {PAKET} --locales de-DE')
        # Startbildschirm aus: Er hängt unter Last und verdeckt dann die App; Vollbild-Hinweis von Android vorab bestätigen
        sh('pm disable-user --user 0 com.google.android.apps.nexuslauncher')
        sh('settings put secure immersive_mode_confirmations confirmed')
        sh('wm size 720x1600')
        sh('wm density 280')
        DICHTE = 280 / 160
        adb('logcat', '-c')
        adb('shell', 'am', 'start', '-W', '-n', START)
        cdp = cdp_verbinden()
        if not merke('WebView erreichbar', cdp):
            return
        warten(cdp, "!!document.querySelector('#txtManualName')", 90)
        if not merke('Angemeldet', anmelden(cdp)):
            bild('00-anmeldung')
            return
        time.sleep(5)
        sender = cdp.js("(async()=>{const a=ApiClient;const r=await a.getJSON(a.getUrl('LiveTv/Channels',{userId:a.getCurrentUserId()}));"
                        "return r.Items.map(i=>({id:i.Id,name:i.Name,nr:+(i.ChannelNumber||i.Number||999)})).sort((x,y)=>x.nr-y.nr)})()") or []
        if not merke('Sender vorhanden', len(sender) >= 8, [s['name'] for s in sender]):
            return
        # ZDF und 3sat: 720p, der Emulator rechnet das Bild ohne Grafikkarte
        erster, zweiter = (next((s for s in sender if s['name'] == n), None) for n in ('ZDF', '3sat'))

        # 1. Einschalten
        spiele(cdp, erster['id'])
        merke('Sender startet', warte(lambda: cdp.js(LAEUFT) == erster['name'], 60), cdp.js(LAEUFT))
        merke('Bild läuft', *bewegt('01-hochkant'))
        b = leiste('02-leiste-hochkant')
        merke('Hochkant: Leiste mit rotem Live-Punkt', roter_punkt(b), roter_punkt(b))
        merke('App noch im Vordergrund', PAKET in sh('dumpsys activity activities | grep -m1 ResumedActivity'))
        sh('settings put system accelerometer_rotation 0')
        sh('settings put system user_rotation 1')
        time.sleep(6)
        time.sleep(20)  # genug Vorlauf zum Zurückspulen
        b = leiste('03-leiste-live')
        w, h = b.size
        punkt = roter_punkt(b)
        u, o = unten(b), worte(b, (0, 0, 0.6, 0.4))
        merke('Live: „Live“ links in der Leiste', punkt and any(re.match('l[il1]ve', x, re.I) for x, _, _ in u), text(u))
        merke('Live: keine Zeiten wie 00:58/01:06, kein Abstand', not zeiten(u) and abstand(u) is None, text(u))
        merke('Live: Titel ist der Sendername ohne Nummer', erster['name'].split()[0].lower() in text(o).lower() and not re.search(r'\b\d+ -', text(o)), text(o))
        programm = next(((x, y) for t, x, y in o if t.lower().startswith('programm')), None)
        merke('Live: Knopf „Programm“ oben links', programm, text(o))
        if not (punkt and programm):
            return
        rand = punkt[0] - 16.5 * DICHTE   # Abstand durch Kameraloch/Systemleisten

        # 2. Zurückspulen: Doppeltipp links = 10 s zurück
        time.sleep(3.5)
        sh(f'input tap {int(w * .2)} {int(h * .5)} & sleep 0.12; input tap {int(w * .2)} {int(h * .5)}; wait')
        b = leiste('04-zurueckgespult')
        ab = abstand(unten(b))
        merke('Zurückgespult: Abstand mit Minus', ab is not None and 8 <= ab <= 20, f'{ab} s | {text(unten(b))} | {meldungen()[-3:]}')
        merke('Zurückgespult: Punkt nicht mehr rot', roter_punkt(b) is None)
        leiste('05-vor-live')
        tipp(punkt[0] + 20 * DICHTE, punkt[1])
        time.sleep(4)
        b = leiste('06-wieder-live')
        merke('Tipp auf „Live“: wieder live, keine Zahl', roter_punkt(b) and abstand(unten(b)) is None, f'{text(unten(b))} | {meldungen()[-3:]}')
        # Ziehen am Balken zur Mitte
        leiste('07-vor-ziehen')
        sh(f'input swipe {int(w - rand - 16 * DICHTE)} {punkt[1]} {int(w * .5)} {punkt[1]} 500')
        b = leiste('08-gezogen')
        gezogen = abstand(unten(b))
        merke('Balken gezogen: Abstand mit Minus', gezogen is not None and gezogen >= 10, f'{gezogen} s | {text(unten(b))} | {meldungen()[-3:]}')
        merke('Bild läuft nach dem Zurückspulen', *bewegt('09-nach-ziehen'))

        # 3. Programm
        leiste('10-vor-programm')
        tipp(*programm)
        time.sleep(5)
        xml = oberflaeche()
        bild('11-programm')
        da = [s['name'] for s in sender if f'text="{html.escape(s["name"])}"' in xml]
        merke('Programm: Sender mit Sendungen', len(da) >= 4 and 'Keine Programmangaben' not in xml, da)
        sh('input keyevent KEYCODE_BACK')
        time.sleep(2)
        xml = oberflaeche()
        merke('Zurück schließt nur die Programmübersicht', 'live_programm_liste' not in xml and cdp.js(LAEUFT) == erster['name'], cdp.js(LAEUFT))
        leiste('12-vor-programm')
        tipp(*programm)
        time.sleep(4)
        xml = oberflaeche()
        m = re.search(r'text="' + re.escape(html.escape(zweiter['name'])) + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
        if merke('Programm: 3sat in der Liste', m, zweiter['name']):
            x1, y1, x2, y2 = map(int, m.groups())
            tipp((x1 + x2) / 2, (y1 + y2) / 2)
            merke('Senderwechsel aus dem Programm', warte(lambda: cdp.js(LAEUFT) == zweiter['name'], 40), cdp.js(LAEUFT))
            merke('Bild läuft nach dem Senderwechsel', *bewegt('13-gewechselt'))
            b = leiste('14-leiste-gewechselt')
            merke('Nach dem Wechsel live, Titel passt', roter_punkt(b) and abstand(unten(b)) is None
                  and zweiter['name'].split()[0].lower() in text(worte(b, (0, 0, .6, .25))).lower(), text(worte(b, (0, 0, .6, .25))))

        # 4. Qualität (vierter Knopf von links, Untertitel-Knopf gibt es bei Sendern nicht)
        leiste('15-vor-qualitaet')
        tipp(rand + (8 + 42 * 3 + 21) * DICHTE, punkt[1] + (67 - 29) * DICHTE)
        time.sleep(2)
        xml = oberflaeche()
        bild('16-qualitaet')
        stufen = [t for t in re.findall(r'text="([^"]+)"', xml) if re.search(r'\d+p', t)]
        merke('Qualität: Auflösungen statt Mbit', any(t.startswith('Automatisch (') for t in stufen) and '432p' in stufen and not any('bps' in t for t in stufen), stufen)
        m = re.search(r'text="432p"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            adb('logcat', '-c')
            tipp((x1 + x2) / 2, (y1 + y2) / 2)
            groessen = []

            def klein():
                groessen[:] = re.findall(r'videoSize \[[^\]]*?(\d+), (\d+)\]', adb('logcat', '-d'))
                return bool(groessen) and int(groessen[-1][1]) <= 440
            merke('Qualität 432p kommt an', warte(klein, 45), groessen[-3:])
            merke('Bild läuft in 432p', *bewegt('17-432p'))
            b = leiste('18-leiste-432p')
            merke('Nach dem Qualitätswechsel live', roter_punkt(b) and abstand(unten(b)) is None, text(unten(b)))
        else:
            sh('input keyevent KEYCODE_BACK')

        # Beenden: zurück zur Oberfläche, Server weiß Bescheid
        time.sleep(3)
        sh('input keyevent KEYCODE_BACK')
        merke('Zurück beendet den Sender', warte(lambda: not cdp.js(LAEUFT), 30), cdp.js(LAEUFT))

        # 5. Film: normale Leiste
        film = cdp.js("(async()=>{const a=ApiClient;const r=await a.getItems(a.getCurrentUserId(),{searchTerm:'Cars-Toons - Bugged',IncludeItemTypes:'Movie',Recursive:true,Limit:1});"
                      "return r.Items[0]&&{id:r.Items[0].Id,name:r.Items[0].Name}})()")
        if merke('Testfilm gefunden', film, film and film['name']):
            time.sleep(3)
            spiele(cdp, film['id'])
            warte(lambda: cdp.js(LAEUFT) == film['name'], 60)
            time.sleep(6)
            b = leiste('20-film')
            u = unten(b)
            merke('Film: normale Leiste mit Zeiten, ohne „Live“', len(zeiten(u)) >= 2 and not roter_punkt(b) and 'programm' not in text(worte(b, (0, 0, .6, .4))).lower(), text(u))
            time.sleep(3)
            sh('input keyevent KEYCODE_BACK')
            time.sleep(4)
    finally:
        sh('settings put system user_rotation 0')
        print('Hänger:', [z[:200] for z in adb('logcat', '-d').splitlines() if 'ANR in' in z or 'am_anr' in z][:5])
        if cdp:
            try:
                print('Abmelden:', cdp.js("(window.ApiClient&&ApiClient.accessToken()?ApiClient.logout():Promise.resolve()).then(function(){return 'ok'},function(){return 'Fehler'})"))
            except Exception as e:  # noqa: BLE001
                print('Abmelden:', type(e).__name__)


try:
    if PW:
        ablauf()
    else:
        merke('KINOLEL_TEST_PW vorhanden', False)
except Exception as e:  # noqa: BLE001
    import traceback
    traceback.print_exc()
    merke('Ablauf', False, f'{type(e).__name__}: {e}')
absturz = adb('logcat', '-d', '-b', 'crash')
eigene = [z for z in absturz.splitlines() if re.search(r'Process: ' + re.escape(PAKET) + r'(, |$)', z)]
merke('App ohne Absturz', not eigene, eigene[:3])
with open(os.path.join(AUS, 'ergebnis.json'), 'w', encoding='utf-8') as f:
    json.dump(ergebnis, f, ensure_ascii=False, indent=1, default=str)
with open(os.path.join(AUS, 'protokoll.txt'), 'w', encoding='utf-8') as f:
    zeilen = '\n'.join(z for z in adb('logcat', '-d').splitlines() if re.search(r'KinoLel|AndroidRuntime|EventLogger', z))
    f.write(re.sub(r'(api_key|ApiKey|Token|access_?token)(["\']?\s*[=:]\s*["\']?)[A-Za-z0-9._-]{12,}', r'\1\2***', zeilen, flags=re.I)[-200000:])
sys.exit(0)
