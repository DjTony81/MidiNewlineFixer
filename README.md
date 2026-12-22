# MidiNewlineFixer

Programma Java Swing + CLI per rimuovere i doppi a capo (`0D 0A` e `0A 0D`) dai meta-eventi **Lyric** (`FF 05`) e **Text** (`FF 01`) nei file MIDI e derivati (`.mid`, `.midi`, `.kar`, `.rmi`, style Yamaha `.sty`/`.prs`/`.sst`, ecc.).

## Cosa fa

- Trasforma automaticamente ogni `0A` (LF) in `0D` (CR), riduce le sequenze di a capo doppi/multipli (`0D 0A`, `0A 0D`, `0D 0D`, `0A 0A`, ecc.) a un singolo `0D`, elimina di default eventuali a capo `0D`/`0A` iniziali e le righe `All right(s) reserved` (con o senza virgolette, su qualsiasi riga, anche divise su più sillabe), e converte automaticamente i MIDI Formato 1 in Formato 0.
- Gestisce sia le coppie interne allo stesso meta-evento sia quelle divise a cavallo di due meta-eventi consecutivi dello stesso tipo.
- Lascia intatti il timing (delta-time), il running status, tutti gli altri eventi MIDI e i chunk non-`MTrk` (es. `CASM`, `OTSc` negli style Yamaha, `INFO` nei RIFF-MIDI `.rmi`).
- **Priorità e formati karaoke Mixage (Input / Output)**: in modalità automatica dà priorità a **WORDBOX / MidiSoft** (SysEx M-Live `00 20 24`, ignorato se contiene solo `?`) → **Lyrics (`FF 05`)** → **Text (`FF 01`)**; l'utente può scegliere in input e in output il formato karaoke (**Tune1000**, **Soft Karaoke `.kar`**, **Solton / Ketron**, **Generalmusic WX** con sillabe `_`, accenti ASCII e accordi con spazio, **WORDBOX / MidiSoft**, **Yamaha XF**, **Lyrics generico `FF 05`**, **Text generico `FF 01`**), con opzione **Tutto maiuscolo** in output, eliminando le altre sorgenti karaoke presenti in favore di quella scelta (preservando accordi `%`, `00 01`, XF `1+8`/`1+5`/`1+2+5` e metadati Soft Karaoke).
- **Incastro testo su WORDBOX (`?`)**: per i file WORDBOX mascherati con parole di soli `?`, permette di caricare un `.txt` (o incollare il testo) e incastra automaticamente le parole negli slot `?` in base alla lunghezza (allineamento DP con supporto a lunghezze simili, unioni 2:1 e divisioni 1:2, preservando il timing originale `08`/`09` e gli accordi).
- **Opzione a capo automatici**: per i file con testo privo di ritorni a capo, inserisce automaticamente `0D` in base alla lunghezza massima della riga (rispettando i confini di parola) e al margine di tempo (pausa in millisecondi) tra due sillabe/note usando la tempo map MIDI.
- Aggiorna automaticamente le lunghezze dei chunk `MTrk` e `RIFF`/`RMID`/`data`.

## Uso

### Interfaccia grafica (GUI)
```bash
java -jar MidiNewlineFixer.jar
```
Supporta Drag & Drop di file/cartelle, modalità anteprima (`Analizza`), selezione multipla nella tabella **Risultati** (cliccando `Elabora/Salva Selezionati` salva su disco solo i file selezionati), opzioni **Tutto maiuscolo** e **Accenti -> apice** (`à` → `a'`, `È` → `E'`), pannello **Anteprima testo** integrato nel form principale (confronto Prima/Dopo, pannello **Dopo** modificabile con prima lettera di ogni evento Lyric/Text colorata in rosso, pulsanti **Applica** in memoria senza scrivere su disco e **Undo** / `Ctrl+Z` attivo fino al salvataggio con `Elabora/Salva`, senza creare file `.bak`, scorciatoie `Ctrl+Invio` per dividere/unire l'inizio sillaba e `Alt+←` / `Alt+→` per spostare il confine di una sillaba esistente, pulsante **Editor sillabe / note...** con piano roll per canale MIDI, aggancio con clic/drag alle note, aggancio sequenziale/auto-snap, inserimento ed evidenziazione di **testo libero** non agganciato alle note (`+ Testo libero` / `Ctrl+N` all'inizio, fine o tick libero, `Ctrl+L` per evidenziare/contrassegnare righe libere, modifica diretta del tick, `Canc` per eliminare), **Importa testo...** / **Esporta testo...** in `.txt` UTF-8 con supporto testo semplice o separatore sillabe `|`, pulsante **Editor accordi...** (timeline a misure/beat con riferimento testo/sillabe, griglia di aggancio configurabile `1/1`, `1/2`, `3/8` per tempi composti `6/8`/`9/8`/`12/8`, `1/4`, `1/8`, `1/16` e terzine `1/2T`, `1/4T`, `1/8T`, `1/16T`, supporto `3/4`/`6/8`/`9/8`/`12/8` e `NoChords`, trasposizione, conversione formato e **Importa/Esporta** nel formato a battute `| Cm Fm | G7 Cm Fm D7 | |`), pulsante **Editor MIDI...** (Mixer canali 1–16 con strumenti GM, volume/pan/reverb/chorus, trasposizione, mute/solo, Tempo BPM & Metadati, **Editor Accordi** con trasposizione e conversione formato, e **Lista Eventi MIDI** completa con filtri e ascolto live), riproduzione Play/Stop, accordi nascosti di default, marcatori `[0D]`/`[0A]` opzionali), cartella di output separata e filtro estensioni personalizzabile.

### Riga di comando (CLI)
```bash
java -jar MidiNewlineFixer.jar [opzioni] <file|cartella>...
```
Opzioni principali:
- `-ext <lista>`: estensioni nelle cartelle (default: `mid,midi,kar,rmi`; `*` = tutte)
- `-no-recursive`: non scendere nelle sottocartelle
- `-no-lyric` / `-no-text`: disattiva `FF 05` o `FF 01`
- `-no-cross-event`: non unire `0D`/`0A` divisi tra due eventi consecutivi
- `-input-format <auto|wordbox|tune1000|softkaraoke|solton|wx|xf|lyric|text>`: formato karaoke da elaborare in input (default: `auto` = WORDBOX valido → Lyrics → Text)
- `-output-format <keep|tune1000|softkaraoke|solton|wx|wordbox|xf|lyric|text>`: formato karaoke di output (default: `keep`; elimina le sorgenti alternative)
- `-uppercase`: converte il testo karaoke in output in `TUTTO MAIUSCOLO` (preserva accordi e metadati)
- `-accents-apostrophe`: converte i caratteri accentati (maiuscoli e minuscoli) nelle rispettive lettere con apice (es. `à` → `a'`, `È` → `E'`)
- `-fit-wordbox <file.txt>`: incastra il testo di `<file.txt>` nelle parole `?` del formato WORDBOX in base alla lunghezza delle parole
- `-auto-newline` / `-max-chars <N>` / `-gap-ms <ms>`: inserisce automaticamente `0D` nei testi senza a capo in base a lunghezza riga (default `36`) e pausa tra sillabe/note in ms (default `1200`)
- `-dry-run`: solo analisi senza scrivere su disco
- `-backup`: crea copia `.bak` prima di sovrascrivere
- `-out <cartella>`: salva i file corretti in una cartella di output
- `-q`: mostra solo i file modificati/con errori e il riepilogo

## Compilazione

- **Linux / macOS**: `./build.sh` genera `MidiNewlineFixer.jar` (compatibile Java 8+).
- **Windows**: `build.bat` genera `MidiNewlineFixer.jar` e, con JDK 17+ (`jpackage`), `dist\MidiNewlineFixer\MidiNewlineFixer.exe`.
