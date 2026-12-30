(() => {
    const scripts = [
        '/native/nativeshell.js',
        '/native/EventEmitter.js',
        // KinoLel (30.12.2026): ohne Zeitstempel – sonst lädt jeder Start die Hauptdatei (520 KB) neu vom Server
        document.currentScript.src.concat('?deferred=true')
    ];
    for (const script of scripts) {
        const scriptElement = document.createElement('script');
        scriptElement.src = script;
        scriptElement.charset = 'utf-8';
        scriptElement.setAttribute('defer', '');
        document.body.appendChild(scriptElement);
    }
    document.currentScript.remove();
})();
