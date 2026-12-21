import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Command-line interface and shared file-discovery utilities for MidiNewlineFixer.
 */
public final class CommandLine {

    public static final String DEFAULT_EXTENSIONS = "mid, midi, kar, rmi";

    private CommandLine() {}

    public static Set<String> parseExtensions(String spec) {
        Set<String> set = new HashSet<String>();
        if (spec == null || spec.trim().isEmpty()) {
            return set;
        }
        String[] parts = spec.split("[,;\\s]+");
        for (String p : parts) {
            String s = p.trim().toLowerCase(Locale.ROOT);
            if (s.isEmpty()) {
                continue;
            }
            if (s.equals("*") || s.equals("*.*")) {
                set.clear();
                return set;
            }
            while (s.startsWith(".")) {
                s = s.substring(1);
            }
            if (!s.isEmpty()) {
                set.add(s);
            }
        }
        return set;
    }

    public static boolean matchesExtensions(Path file, Set<String> extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return true;
        }
        Path namePath = file.getFileName();
        if (namePath == null) {
            return false;
        }
        String name = namePath.toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return false;
        }
        return extensions.contains(name.substring(dot + 1));
    }

    public static final class FileEntry {
        public final Path inputFile;
        public final Path baseDir;

        public FileEntry(Path inputFile, Path baseDir) {
            this.inputFile = inputFile;
            this.baseDir = baseDir;
        }

        public Path resolveOutput(Path outDir) {
            if (outDir == null) {
                return null;
            }
            if (baseDir != null) {
                Path rel = baseDir.relativize(inputFile);
                return outDir.resolve(rel);
            }
            return outDir.resolve(inputFile.getFileName());
        }
    }

    private static Path canonicalKey(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    public static List<FileEntry> collectFiles(List<Path> inputs, boolean recursive,
                                               final Set<String> extensions) throws IOException {
        final List<FileEntry> result = new ArrayList<FileEntry>();
        final Set<Path> seen = new HashSet<Path>();

        for (final Path input : inputs) {
            if (!Files.exists(input)) {
                throw new IOException("Percorso non trovato: " + input);
            }
            if (Files.isRegularFile(input)) {
                if (seen.add(canonicalKey(input))) {
                    result.add(new FileEntry(input, null));
                }
            } else if (Files.isDirectory(input)) {
                if (recursive) {
                    Files.walkFileTree(input, new SimpleFileVisitor<Path>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (attrs.isRegularFile() && matchesExtensions(file, extensions)) {
                                if (seen.add(canonicalKey(file))) {
                                    result.add(new FileEntry(file, input));
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } else {
                    try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(input)) {
                        for (Path file : ds) {
                            if (Files.isRegularFile(file) && matchesExtensions(file, extensions)) {
                                if (seen.add(canonicalKey(file))) {
                                    result.add(new FileEntry(file, input));
                                }
                            }
                        }
                    }
                }
            }
        }

        Collections.sort(result, new Comparator<FileEntry>() {
            @Override
            public int compare(FileEntry a, FileEntry b) {
                return a.inputFile.toString().compareToIgnoreCase(b.inputFile.toString());
            }
        });
        return result;
    }

    public static int run(String[] args) {
        MidiFixer.Options options = new MidiFixer.Options();
        options.createBackup = false; // CLI defaults to no backup unless -backup is passed
        boolean recursive = true;
        boolean quiet = false;
        String extSpec = DEFAULT_EXTENSIONS;
        Path outDir = null;
        Path fitWordBoxTxt = null;
        List<Path> inputs = new ArrayList<Path>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("-h") || arg.equals("--help") || arg.equals("/?")) {
                printHelp();
                return 0;
            } else if (arg.equals("-r") || arg.equals("--recursive")) {
                recursive = true;
            } else if (arg.equals("-no-recursive") || arg.equals("--no-recursive")) {
                recursive = false;
            } else if (arg.equals("-dry-run") || arg.equals("--dry-run") || arg.equals("-check") || arg.equals("--check")) {
                options.dryRun = true;
            } else if (arg.equals("-backup") || arg.equals("--backup")) {
                options.createBackup = true;
            } else if (arg.equals("-no-lyric") || arg.equals("--no-lyric")) {
                options.fixLyric = false;
            } else if (arg.equals("-no-text") || arg.equals("--no-text")) {
                options.fixText = false;
            } else if (arg.equals("-no-cross-event") || arg.equals("--no-cross-event")) {
                options.fixCrossEvent = false;
            } else if (arg.equals("-auto-newline") || arg.equals("--auto-newline")) {
                options.autoInsertNewlines = true;
            } else if (arg.equals("-uppercase") || arg.equals("--uppercase")) {
                options.uppercaseOutput = true;
            } else if (arg.equals("-accents-apostrophe") || arg.equals("--accents-apostrophe")) {
                options.accentsToApostrophe = true;
            } else if (arg.equals("-fit-wordbox") || arg.equals("--fit-wordbox")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-")) {
                    System.err.println("Errore: manca il file .txt per " + arg);
                    return 2;
                }
                fitWordBoxTxt = Paths.get(args[++i]);
            } else if (arg.equals("-max-chars") || arg.equals("--max-chars")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-")) {
                    System.err.println("Errore: manca il valore per " + arg);
                    return 2;
                }
                try {
                    int val = Integer.parseInt(args[++i]);
                    if (val < 8) {
                        System.err.println("Errore: " + arg + " deve essere >= 8");
                        return 2;
                    }
                    options.autoInsertNewlines = true;
                    options.autoNewlineMaxChars = val;
                } catch (NumberFormatException ex) {
                    System.err.println("Errore: valore non valido per " + arg);
                    return 2;
                }
            } else if (arg.equals("-gap-ms") || arg.equals("--gap-ms")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-")) {
                    System.err.println("Errore: manca il valore per " + arg);
                    return 2;
                }
                try {
                    int val = Integer.parseInt(args[++i]);
                    if (val < 50) {
                        System.err.println("Errore: " + arg + " deve essere >= 50");
                        return 2;
                    }
                    options.autoInsertNewlines = true;
                    options.autoNewlineGapMs = val;
                } catch (NumberFormatException ex) {
                    System.err.println("Errore: valore non valido per " + arg);
                    return 2;
                }
            } else if (arg.equals("-input-format") || arg.equals("--input-format")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-")) {
                    System.err.println("Errore: manca il valore per " + arg);
                    return 2;
                }
                String v = args[++i].trim().toLowerCase(Locale.ROOT);
                if (v.equals("auto")) {
                    options.inputSource = MidiFixer.InputLyricSource.AUTO;
                } else if (v.equals("wordbox") || v.equals("midisoft")) {
                    options.inputSource = MidiFixer.InputLyricSource.WORDBOX;
                } else if (v.equals("tune1000") || v.equals("tune")) {
                    options.inputSource = MidiFixer.InputLyricSource.TUNE1000;
                } else if (v.equals("softkaraoke") || v.equals("soft-karaoke") || v.equals("kar")) {
                    options.inputSource = MidiFixer.InputLyricSource.SOFT_KARAOKE;
                } else if (v.equals("solton") || v.equals("ketron")) {
                    options.inputSource = MidiFixer.InputLyricSource.SOLTON;
                } else if (v.equals("wx") || v.equals("gem") || v.equals("generalmusic") || v.equals("generalmusic-wx")) {
                    options.inputSource = MidiFixer.InputLyricSource.GENERALMUSIC_WX;
                } else if (v.equals("xf") || v.equals("yamaha") || v.equals("yamaha-xf")) {
                    options.inputSource = MidiFixer.InputLyricSource.YAMAHA_XF;
                } else if (v.equals("lyric") || v.equals("lyrics")) {
                    options.inputSource = MidiFixer.InputLyricSource.LYRIC;
                } else if (v.equals("text")) {
                    options.inputSource = MidiFixer.InputLyricSource.TEXT;
                } else {
                    System.err.println("Errore: valore non valido per " + arg
                            + " (atteso: auto, wordbox, tune1000, softkaraoke, solton, wx, xf, lyric, text)");
                    return 2;
                }
            } else if (arg.equals("-output-format") || arg.equals("--output-format")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-")) {
                    System.err.println("Errore: manca il valore per " + arg);
                    return 2;
                }
                String v = args[++i].trim().toLowerCase(Locale.ROOT);
                if (v.equals("keep")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.KEEP;
                } else if (v.equals("tune1000") || v.equals("tune")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.TUNE1000;
                } else if (v.equals("softkaraoke") || v.equals("soft-karaoke") || v.equals("kar")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.SOFT_KARAOKE;
                } else if (v.equals("solton") || v.equals("ketron")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.SOLTON;
                } else if (v.equals("wx") || v.equals("gem") || v.equals("generalmusic") || v.equals("generalmusic-wx")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.GENERALMUSIC_WX;
                } else if (v.equals("wordbox") || v.equals("midisoft")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.WORDBOX;
                } else if (v.equals("xf") || v.equals("yamaha") || v.equals("yamaha-xf")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.YAMAHA_XF;
                } else if (v.equals("lyric") || v.equals("lyrics")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.LYRIC;
                } else if (v.equals("text")) {
                    options.outputFormat = MidiFixer.OutputLyricFormat.TEXT;
                } else {
                    System.err.println("Errore: valore non valido per " + arg
                            + " (atteso: keep, tune1000, softkaraoke, solton, wx, wordbox, xf, lyric, text)");
                    return 2;
                }
            } else if (arg.equals("-q") || arg.equals("--quiet")) {
                quiet = true;
            } else if (arg.equals("-ext") || arg.equals("--ext")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-")) {
                    System.err.println("Errore: manca il valore per " + arg);
                    return 2;
                }
                extSpec = args[++i];
            } else if (arg.equals("-out") || arg.equals("--out")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-")) {
                    System.err.println("Errore: manca il valore per " + arg);
                    return 2;
                }
                outDir = Paths.get(args[++i]);
            } else if (arg.startsWith("-")) {
                System.err.println("Opzione sconosciuta: " + arg);
                printHelp();
                return 2;
            } else {
                inputs.add(Paths.get(arg));
            }
        }

        if (inputs.isEmpty()) {
            printHelp();
            return 2;
        }
        if (!options.fixLyric && !options.fixText
                && options.inputSource != MidiFixer.InputLyricSource.WORDBOX) {
            System.err.println("Errore: almeno uno tra Lyric (FF 05) e Text (FF 01) deve essere attivo (oppure -input-format wordbox).");
            return 2;
        }

        Set<String> extensions = parseExtensions(extSpec);
        List<FileEntry> files;
        try {
            files = collectFiles(inputs, recursive, extensions);
        } catch (IOException e) {
            System.err.println("Errore: " + e.getMessage());
            return 1;
        }

        if (files.isEmpty()) {
            System.out.println("Nessun file trovato.");
            return 0;
        }

        String fitWordBoxText = null;
        if (fitWordBoxTxt != null) {
            try {
                fitWordBoxText = new String(Files.readAllBytes(fitWordBoxTxt), StandardCharsets.UTF_8);
            } catch (IOException e) {
                System.err.println("Errore lettura file testo -fit-wordbox: " + e.getMessage());
                return 1;
            }
        }

        int total = files.size();
        int affected = 0;
        int totalFixes = 0;
        int wordBoxQ = 0;
        int errors = 0;
        Set<Path> usedOutputs = new HashSet<Path>();

        for (FileEntry entry : files) {
            try {
                Path outPath = entry.resolveOutput(outDir);
                if (outPath != null) {
                    Path normOut = outPath.toAbsolutePath().normalize();
                    if (!usedOutputs.add(normOut)) {
                        errors++;
                        System.err.println("[ERRORE] " + entry.inputFile
                                + " -> conflitto di destinazione in output: " + outPath);
                        continue;
                    }
                }
                MidiFixer.Result res;
                if (fitWordBoxText != null) {
                    byte[] raw = Files.readAllBytes(entry.inputFile);
                    MidiFixer.WordBoxFitResult fit = MidiFixer.fitTextIntoWordBox(
                            raw, fitWordBoxText, new MidiFixer.WordBoxFitOptions());
                    if (!fit.ok) {
                        errors++;
                        System.err.println("[ERRORE] " + entry.inputFile + " -> " + fit.error);
                        continue;
                    }
                    res = MidiFixer.fixBytes(fit.outputBytes, options);
                    byte[] finalBytes = (res.validMidi && res.outputBytes != null) ? res.outputBytes : fit.outputBytes;
                    if (!options.dryRun) {
                        MidiFixer.saveBytesToFile(entry.inputFile, outPath, finalBytes, options.createBackup);
                    }
                    affected++;
                    totalFixes += fit.matchedSlots + res.totalFixes();
                    String tag = options.dryRun ? "[DA CORREGGERE]" : "[CORRETTO]";
                    System.out.println(tag + " " + entry.inputFile + " -> WORDBOX incastrate: "
                            + fit.matchedSlots + "/" + fit.totalSlots
                            + " (" + fit.exactMatches + " esatte)");
                    continue;
                }
                res = MidiFixer.fixFile(entry.inputFile, outPath, options);
                if (res.validMidi && res.wordBoxQuestionMarks) {
                    wordBoxQ++;
                }
                if (!res.validMidi) {
                    errors++;
                    System.err.println("[ERRORE] " + entry.inputFile + " -> " + res.error);
                } else if (res.modified()) {
                    affected++;
                    totalFixes += res.totalFixes();
                    String tag = options.dryRun ? "[DA CORREGGERE]" : "[CORRETTO]";
                    System.out.println(tag + " " + entry.inputFile + " -> " + formatDetails(res));
                } else if (res.wordBoxQuestionMarks) {
                    System.out.println("[WORDBOX (?)] " + entry.inputFile
                            + " -> WORDBOX mascherato con '?' (usa -fit-wordbox <file.txt>)");
                } else if (res.unsyncedSingleText) {
                    if (!quiet) {
                        System.out.println("[OK] " + entry.inputFile
                                + " -> solo 1 riga di testo non sincronizzata (ignorato)");
                    }
                } else if (!quiet) {
                    System.out.println("[OK] " + entry.inputFile + " -> nessun doppio a capo");
                }
            } catch (IOException e) {
                errors++;
                System.err.println("[ERRORE] " + entry.inputFile + " -> " + e.getMessage());
            }
        }

        String verb = options.dryRun ? "Da correggere" : "Corretti";
        System.out.println("Riepilogo: " + total + " file analizzati, " + affected + " " + verb.toLowerCase(Locale.ROOT)
                + ", " + totalFixes + " correzioni totali"
                + (wordBoxQ > 0 ? ", " + wordBoxQ + " WORDBOX (?)" : "")
                + ", " + errors + " errori.");
        return errors > 0 ? 1 : 0;
    }

    public static String formatDetails(MidiFixer.Result res) {
        StringBuilder sb = new StringBuilder();
        if (res.lyricFixes > 0) {
            sb.append("Lyric: ").append(res.lyricFixes);
        }
        if (res.textFixes > 0) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("Text: ").append(res.textFixes);
        }
        if (res.crossEventFixes > 0) {
            sb.append(" (tra eventi: ").append(res.crossEventFixes).append(")");
        }
        if (res.convertedToFormat0) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("Formato 0");
        }
        if (res.wordBoxQuestionMarks) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("WORDBOX (?)");
        }
        if (res.riffMidi) {
            sb.append(" [RIFF-MIDI]");
        }
        return sb.toString();
    }

    private static void printHelp() {
        System.out.println("MidiNewlineFixer - Rimuove doppi a capo (0D 0A / 0A 0D) nei file MIDI/KAR/RMI");
        System.out.println();
        System.out.println("Uso:");
        System.out.println("  java -jar MidiNewlineFixer.jar                         Avvia la GUI Swing");
        System.out.println("  java -jar MidiNewlineFixer.jar [opzioni] <file|dir>... Esegue da riga di comando");
        System.out.println();
        System.out.println("Opzioni:");
        System.out.println("  -ext <lista>       Estensioni da elaborare nelle cartelle (default: mid,midi,kar,rmi; * = tutte)");
        System.out.println("  -no-recursive      Non scendere nelle sottocartelle");
        System.out.println("  -no-lyric          Non modificare i meta-eventi Lyric (FF 05)");
        System.out.println("  -no-text           Non modificare i meta-eventi Text (FF 01)");
        System.out.println("  -no-cross-event    Non unire 0D/0A divisi tra due eventi consecutivi");
        System.out.println("  -auto-newline      Inserisce automaticamente 0D nei testi senza a capo");
        System.out.println("  -max-chars <N>     Lunghezza massima riga in caratteri (default: 36, attiva -auto-newline)");
        System.out.println("  -gap-ms <ms>       Pausa minima tra sillabe/note in ms (default: 1200, attiva -auto-newline)");
        System.out.println("  -input-format <f>  Formato input: auto, wordbox, tune1000, softkaraoke, solton, wx, xf, lyric, text");
        System.out.println("  -output-format <f> Formato output: keep, tune1000, softkaraoke, solton, wx, wordbox, xf, lyric, text");
        System.out.println("  -uppercase            Converte il testo karaoke in output in TUTTO MAIUSCOLO");
        System.out.println("  -accents-apostrophe   Converte lettere accentate (maiuscole/minuscole) in lettera+apice (es. à -> a', È -> E')");
        System.out.println("  -fit-wordbox <txt> Incastra il testo .txt nelle parole '?' del formato WORDBOX");
        System.out.println("  -dry-run           Solo analisi, nessuna scrittura su disco");
        System.out.println("  -backup            Crea copia .bak prima di sovrascrivere");
        System.out.println("  -out <cartella>    Salva i file corretti in una cartella di output");
        System.out.println("  -q, --quiet        Mostra solo i file modificati/con errori e il riepilogo");
        System.out.println("  -h, --help         Mostra questo aiuto");
    }
}
