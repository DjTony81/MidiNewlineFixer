import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Byte-preserving parser and fixer for Standard MIDI Files (SMF: .mid, .midi, .kar,
 * Yamaha styles, etc.) and RIFF-MIDI (.rmi).
 *
 * Collapses paired CR+LF (0D 0A) and LF+CR (0A 0D) sequences in Lyric (FF 05) and/or
 * Text (FF 01) meta-events into a single newline byte (0D or 0A), both within a single
 * meta-event and across consecutive meta-events of the same type in the same track.
 *
 * All other chunks (MThd, CASM, OTSc, RIFF INFO, etc.), track events, running status,
 * and tick timings are preserved verbatim.
 */
public final class MidiFixer {

    public static final byte CR = 0x0D;
    public static final byte LF = 0x0A;

    public static final int META_TEXT = 0x01;
    public static final int META_LYRIC = 0x05;
    public static final int META_WORDBOX = 0x105;

    public enum InputLyricSource {
        AUTO,
        WORDBOX,
        TUNE1000,
        SOFT_KARAOKE,
        SOLTON,
        GENERALMUSIC_WX,
        YAMAHA_XF,
        LYRIC,
        TEXT
    }

    public enum OutputLyricFormat {
        KEEP,
        TUNE1000,
        SOFT_KARAOKE,
        SOLTON,
        GENERALMUSIC_WX,
        WORDBOX,
        YAMAHA_XF,
        LYRIC,
        TEXT
    }

    public static InputLyricSource baseInputChannel(InputLyricSource src) {
        if (src == null || src == InputLyricSource.AUTO) {
            return src;
        }
        if (src == InputLyricSource.WORDBOX) {
            return InputLyricSource.WORDBOX;
        }
        if (src == InputLyricSource.TEXT || src == InputLyricSource.SOFT_KARAOKE) {
            return InputLyricSource.TEXT;
        }
        return InputLyricSource.LYRIC;
    }

    private static boolean isTextOutputFormat(OutputLyricFormat fmt) {
        return fmt == OutputLyricFormat.TEXT || fmt == OutputLyricFormat.SOFT_KARAOKE;
    }

    public static final class Options {
        public byte targetByte = CR;
        public boolean fixLyric = true;
        public boolean fixText = true;
        public boolean fixCrossEvent = true;
        public boolean collapseDuplicates = true;
        public boolean stripLeadingNewlines = true;
        public boolean stripLeadingLineSpaces = true;
        public boolean stripAllRightsReserved = true;
        public boolean ignoreSingleUnsyncedLine = true;
        public boolean autoInsertNewlines = false;
        public int autoNewlineMaxChars = 36;
        public int autoNewlineGapMs = 1200;
        public InputLyricSource inputSource = InputLyricSource.AUTO;
        public OutputLyricFormat outputFormat = OutputLyricFormat.KEEP;
        public boolean uppercaseOutput = false;
        public boolean accentsToApostrophe = false;
        public boolean dryRun = false;
        public boolean createBackup = true;

        public Options copy() {
            Options o = new Options();
            o.targetByte = this.targetByte;
            o.fixLyric = this.fixLyric;
            o.fixText = this.fixText;
            o.fixCrossEvent = this.fixCrossEvent;
            o.collapseDuplicates = this.collapseDuplicates;
            o.stripLeadingNewlines = this.stripLeadingNewlines;
            o.stripLeadingLineSpaces = this.stripLeadingLineSpaces;
            o.stripAllRightsReserved = this.stripAllRightsReserved;
            o.ignoreSingleUnsyncedLine = this.ignoreSingleUnsyncedLine;
            o.autoInsertNewlines = this.autoInsertNewlines;
            o.autoNewlineMaxChars = this.autoNewlineMaxChars;
            o.autoNewlineGapMs = this.autoNewlineGapMs;
            o.inputSource = this.inputSource;
            o.outputFormat = this.outputFormat;
            o.uppercaseOutput = this.uppercaseOutput;
            o.accentsToApostrophe = this.accentsToApostrophe;
            o.dryRun = this.dryRun;
            o.createBackup = this.createBackup;
            return o;
        }
    }

    public static final class Result {
        public final boolean validMidi;
        public final boolean riffMidi;
        public final int lyricFixes;
        public final int textFixes;
        public final int crossEventFixes;
        public final int tracksModified;
        public final byte[] outputBytes;
        public final String error;
        public final boolean convertedToFormat0;
        public final boolean wordBoxQuestionMarks;
        public final boolean unsyncedSingleText;

        public Result(boolean validMidi, boolean riffMidi, int lyricFixes, int textFixes,
                      int crossEventFixes, int tracksModified, byte[] outputBytes, String error) {
            this(validMidi, riffMidi, lyricFixes, textFixes, crossEventFixes, tracksModified,
                    outputBytes, error, false, false, false);
        }

        public Result(boolean validMidi, boolean riffMidi, int lyricFixes, int textFixes,
                      int crossEventFixes, int tracksModified, byte[] outputBytes, String error,
                      boolean convertedToFormat0) {
            this(validMidi, riffMidi, lyricFixes, textFixes, crossEventFixes, tracksModified,
                    outputBytes, error, convertedToFormat0, false, false);
        }

        public Result(boolean validMidi, boolean riffMidi, int lyricFixes, int textFixes,
                      int crossEventFixes, int tracksModified, byte[] outputBytes, String error,
                      boolean convertedToFormat0, boolean wordBoxQuestionMarks) {
            this(validMidi, riffMidi, lyricFixes, textFixes, crossEventFixes, tracksModified,
                    outputBytes, error, convertedToFormat0, wordBoxQuestionMarks, false);
        }

        public Result(boolean validMidi, boolean riffMidi, int lyricFixes, int textFixes,
                      int crossEventFixes, int tracksModified, byte[] outputBytes, String error,
                      boolean convertedToFormat0, boolean wordBoxQuestionMarks, boolean unsyncedSingleText) {
            this.validMidi = validMidi;
            this.riffMidi = riffMidi;
            this.lyricFixes = lyricFixes;
            this.textFixes = textFixes;
            this.crossEventFixes = crossEventFixes;
            this.tracksModified = tracksModified;
            this.outputBytes = outputBytes;
            this.error = error;
            this.convertedToFormat0 = convertedToFormat0;
            this.wordBoxQuestionMarks = wordBoxQuestionMarks;
            this.unsyncedSingleText = unsyncedSingleText;
        }

        Result withWordBoxQuestionMarks(boolean wbQ) {
            if (this.wordBoxQuestionMarks == wbQ) {
                return this;
            }
            return new Result(validMidi, riffMidi, lyricFixes, textFixes, crossEventFixes,
                    tracksModified, outputBytes, error, convertedToFormat0, wbQ, unsyncedSingleText);
        }

        public int totalFixes() {
            return lyricFixes + textFixes;
        }

        public boolean modified() {
            return (totalFixes() > 0 || convertedToFormat0) && outputBytes != null;
        }
    }

    private MidiFixer() {}

    public static Result fixBytes(byte[] data, Options options) {
        if (data == null || data.length < 14) {
            return new Result(false, false, 0, 0, 0, 0, null, "File troppo corto o non MIDI");
        }
        if (matchesAscii(data, 0, "RIFF") && data.length >= 20 && matchesAscii(data, 8, "RMID")) {
            Result r = fixRiffMidi(data, options);
            return r.validMidi ? r.withWordBoxQuestionMarks(hasQuestionMarkWordBox(data)) : r;
        }
        if (matchesAscii(data, 0, "MThd")) {
            Result r = fixSmf(data, options, false);
            return r.validMidi ? r.withWordBoxQuestionMarks(hasQuestionMarkWordBox(data)) : r;
        }
        return new Result(false, false, 0, 0, 0, 0, null, "Intestazione non MIDI (atteso MThd o RIFF/RMID)");
    }

    public static Result fixFile(Path inputFile, Path outputFile, Options options) throws IOException {
        byte[] data = Files.readAllBytes(inputFile);
        Result res = fixBytes(data, options);
        if (!res.validMidi || !res.modified() || options.dryRun) {
            return res;
        }
        saveBytesToFile(inputFile, outputFile, res.outputBytes, options.createBackup);
        return res;
    }

    public static void saveBytesToFile(Path inputFile, Path outputFile, byte[] outBytes,
                                       boolean createBackup) throws IOException {
        Path target = (outputFile != null) ? outputFile : inputFile;
        boolean inPlace = target.toAbsolutePath().normalize()
                .equals(inputFile.toAbsolutePath().normalize());
        if (inPlace && Files.isSymbolicLink(inputFile)) {
            target = inputFile.toRealPath();
        }

        if (inPlace && createBackup) {
            Path backup = target.resolveSibling(target.getFileName().toString() + ".bak");
            if (!Files.exists(backup)) {
                Files.copy(target, backup, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }

        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path tmp = Files.createTempFile(parent, ".mnf-", ".tmp");
        try {
            Files.write(tmp, outBytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {}
            throw e;
        }
    }

    private static Result fixRiffMidi(byte[] data, Options options) {
        long riffSize = readUInt32LE(data, 4);
        int riffEnd = (int) Math.min(data.length, 8L + riffSize);
        if (riffEnd < 12) {
            return new Result(false, true, 0, 0, 0, 0, null, "Chunk RIFF non valido");
        }

        ByteArrayOutputStream body = new ByteArrayOutputStream(data.length);
        body.write('R');
        body.write('M');
        body.write('I');
        body.write('D');

        int pos = 12;
        boolean foundData = false;
        boolean convertedToFormat0 = false;
        boolean unsyncedSingleText = false;
        int lyricFixes = 0;
        int textFixes = 0;
        int crossFixes = 0;
        int tracksMod = 0;

        while (pos + 8 <= riffEnd) {
            boolean isData = matchesAscii(data, pos, "data");
            long chunkLenLong = readUInt32LE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > riffEnd) {
                body.write(data, pos, riffEnd - pos);
                pos = riffEnd;
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            int pad = (chunkLen & 1) == 1 && (payloadStart + chunkLen < riffEnd) ? 1 : 0;

            if (isData && chunkLen >= 14 && matchesAscii(data, payloadStart, "MThd")) {
                foundData = true;
                byte[] smfBytes = Arrays.copyOfRange(data, payloadStart, payloadStart + chunkLen);
                Result smfRes = fixSmf(smfBytes, options, true);
                if (!smfRes.validMidi) {
                    return new Result(false, true, 0, 0, 0, 0, null, smfRes.error);
                }
                lyricFixes += smfRes.lyricFixes;
                textFixes += smfRes.textFixes;
                crossFixes += smfRes.crossEventFixes;
                tracksMod += smfRes.tracksModified;
                if (smfRes.convertedToFormat0) {
                    convertedToFormat0 = true;
                }
                if (smfRes.unsyncedSingleText) {
                    unsyncedSingleText = true;
                }

                byte[] outSmf = smfRes.modified() ? smfRes.outputBytes : smfBytes;
                body.write(data, pos, 4);
                writeUInt32LE(body, outSmf.length);
                body.write(outSmf, 0, outSmf.length);
                if ((outSmf.length & 1) == 1) {
                    body.write(0);
                }
            } else {
                int rawLen = 8 + chunkLen + pad;
                body.write(data, pos, rawLen);
            }

            pos = payloadStart + chunkLen + pad;
        }

        if (pos < riffEnd) {
            body.write(data, pos, riffEnd - pos);
        }

        if (!foundData) {
            return new Result(false, true, 0, 0, 0, 0, null, "Chunk 'data' SMF non trovato nel file RIFF-MIDI");
        }

        if (lyricFixes + textFixes == 0 && !convertedToFormat0) {
            return new Result(true, true, 0, 0, 0, 0, null, null, false, false, unsyncedSingleText);
        }

        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + bodyBytes.length + (data.length - riffEnd));
        out.write('R');
        out.write('I');
        out.write('F');
        out.write('F');
        writeUInt32LE(out, bodyBytes.length);
        out.write(bodyBytes, 0, bodyBytes.length);
        if (riffEnd < data.length) {
            out.write(data, riffEnd, data.length - riffEnd);
        }

        return new Result(true, true, lyricFixes, textFixes, crossFixes, tracksMod,
                out.toByteArray(), null, convertedToFormat0);
    }

    private static final class MergedEvent {
        long absTick;
        int trackIndex;
        int order;
        int port;
        byte[] body;
    }

    private static byte[] mergeTracksToFormat0(byte[] data, List<int[]> mtrkRanges) {
        List<MergedEvent> all = new ArrayList<MergedEvent>();
        long maxTick = 0;
        boolean anyPortUsed = false;

        for (int tIdx = 0; tIdx < mtrkRanges.size(); tIdx++) {
            int start = mtrkRanges.get(tIdx)[0];
            int end = mtrkRanges.get(tIdx)[1];
            int pos = start;
            int runningStatus = 0;
            int currentPort = -1;
            long tick = 0;
            int order = 0;

            while (pos < end) {
                VlqResult delta = readVlq(data, pos, end);
                if (!delta.ok) {
                    return null;
                }
                tick += delta.value;
                if (tick > maxTick) {
                    maxTick = tick;
                }
                pos = delta.nextPos;
                if (pos >= end) {
                    return null;
                }

                int b = data[pos] & 0xFF;
                if (b == 0xFF) {
                    if (pos + 2 >= end) {
                        return null;
                    }
                    int metaType = data[pos + 1] & 0xFF;
                    VlqResult lenRes = readVlq(data, pos + 2, end);
                    if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                        return null;
                    }
                    int nextPos = lenRes.nextPos + (int) lenRes.value;
                    if (metaType == 0x2F) {
                        pos = nextPos;
                        break;
                    }
                    if (metaType == 0x21 && lenRes.value == 1) {
                        currentPort = data[lenRes.nextPos] & 0xFF;
                        anyPortUsed = true;
                    } else {
                        boolean dropTrackName = false;
                        if (metaType == 0x03) {
                            if (tIdx > 0) {
                                dropTrackName = true;
                            } else {
                                String tn = new String(data, lenRes.nextPos, (int) lenRes.value, MIDI_TEXT_CHARSET)
                                        .toLowerCase(Locale.ROOT);
                                if (tn.contains("chord") || tn.contains("accord")) {
                                    dropTrackName = true;
                                }
                            }
                        }
                        if (!dropTrackName) {
                            MergedEvent me = new MergedEvent();
                            me.absTick = tick;
                            me.trackIndex = tIdx;
                            me.order = order++;
                            me.port = currentPort;
                            me.body = Arrays.copyOfRange(data, pos, nextPos);
                            all.add(me);
                        }
                    }
                    pos = nextPos;
                } else if (b == 0xF0 || b == 0xF7) {
                    runningStatus = 0;
                    VlqResult lenRes = readVlq(data, pos + 1, end);
                    if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                        return null;
                    }
                    int nextPos = lenRes.nextPos + (int) lenRes.value;
                    MergedEvent me = new MergedEvent();
                    me.absTick = tick;
                    me.trackIndex = tIdx;
                    me.order = order++;
                    me.port = currentPort;
                    me.body = Arrays.copyOfRange(data, pos, nextPos);
                    all.add(me);
                    pos = nextPos;
                } else if (b >= 0x80 && b <= 0xEF) {
                    runningStatus = b;
                    int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                    int nextPos = pos + 1 + dataBytes;
                    if (nextPos > end) {
                        return null;
                    }
                    MergedEvent me = new MergedEvent();
                    me.absTick = tick;
                    me.trackIndex = tIdx;
                    me.order = order++;
                    me.port = currentPort;
                    me.body = Arrays.copyOfRange(data, pos, nextPos);
                    all.add(me);
                    pos = nextPos;
                } else if (b < 0x80) {
                    if (runningStatus < 0x80 || runningStatus > 0xEF) {
                        return null;
                    }
                    int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                    int nextPos = pos + dataBytes;
                    if (nextPos > end) {
                        return null;
                    }
                    byte[] body = new byte[1 + dataBytes];
                    body[0] = (byte) runningStatus;
                    System.arraycopy(data, pos, body, 1, dataBytes);
                    MergedEvent me = new MergedEvent();
                    me.absTick = tick;
                    me.trackIndex = tIdx;
                    me.order = order++;
                    me.port = currentPort;
                    me.body = body;
                    all.add(me);
                    pos = nextPos;
                } else {
                    if (b < 0xF8) {
                        runningStatus = 0;
                    }
                    int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                    int nextPos = pos + 1 + dataBytes;
                    if (nextPos > end) {
                        return null;
                    }
                    MergedEvent me = new MergedEvent();
                    me.absTick = tick;
                    me.trackIndex = tIdx;
                    me.order = order++;
                    me.port = currentPort;
                    me.body = Arrays.copyOfRange(data, pos, nextPos);
                    all.add(me);
                    pos = nextPos;
                }
            }
        }

        Collections.sort(all, new Comparator<MergedEvent>() {
            @Override
            public int compare(MergedEvent a, MergedEvent b) {
                if (a.absTick != b.absTick) {
                    return a.absTick < b.absTick ? -1 : 1;
                }
                if (a.trackIndex != b.trackIndex) {
                    return a.trackIndex < b.trackIndex ? -1 : 1;
                }
                return Integer.compare(a.order, b.order);
            }
        });

        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        long prevTick = 0;
        int emittedPort = -1;
        for (int i = 0; i < all.size(); i++) {
            MergedEvent me = all.get(i);
            if (anyPortUsed && me.body.length > 0) {
                int b0 = me.body[0] & 0xFF;
                boolean portScoped = (b0 >= 0x80 && b0 <= 0xEF) || b0 == 0xF0 || b0 == 0xF7;
                if (portScoped) {
                    int targetPort = (me.port >= 0) ? me.port : 0;
                    if (targetPort != emittedPort) {
                        writeVlq(out, me.absTick - prevTick);
                        prevTick = me.absTick;
                        out.write(0xFF);
                        out.write(0x21);
                        out.write(0x01);
                        out.write(targetPort);
                        emittedPort = targetPort;
                    }
                }
            }
            writeVlq(out, me.absTick - prevTick);
            prevTick = me.absTick;
            out.write(me.body, 0, me.body.length);
        }
        writeVlq(out, Math.max(0L, maxTick - prevTick));
        out.write(0xFF);
        out.write(0x2F);
        out.write(0x00);
        return out.toByteArray();
    }

    private static Result fixSmf(byte[] data, Options options, boolean fromRiff) {
        long headerLen = readUInt32BE(data, 4);
        if (headerLen < 6 || 8L + headerLen > data.length) {
            return new Result(false, fromRiff, 0, 0, 0, 0, null, "Intestazione MThd non valida");
        }

        int smfFormat = ((data[8] & 0xFF) << 8) | (data[9] & 0xFF);
        int headerEnd = (int) (8L + headerLen);

        List<int[]> mtrkRanges = new ArrayList<int[]>();
        List<int[]> nonMtrkChunks = new ArrayList<int[]>();
        int trailingStart = -1;
        int scanPos = headerEnd;

        while (scanPos + 8 <= data.length) {
            boolean isMTrk = matchesAscii(data, scanPos, "MTrk");
            long chunkLenLong = readUInt32BE(data, scanPos + 4);
            if (chunkLenLong < 0 || scanPos + 8L + chunkLenLong > data.length) {
                trailingStart = scanPos;
                scanPos = data.length;
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = scanPos + 8;
            if (isMTrk) {
                mtrkRanges.add(new int[]{payloadStart, payloadStart + chunkLen});
            } else {
                nonMtrkChunks.add(new int[]{scanPos, 8 + chunkLen});
            }
            scanPos = payloadStart + chunkLen;
        }
        if (trailingStart < 0 && scanPos < data.length) {
            trailingStart = scanPos;
        }

        // Files with only a single unsynchronized text/lyric/WORDBOX line (not synced to melody notes)
        // must not be classified as "Da correggere", regardless of the selected karaoke input/output format.
        boolean checkSingleUnsynced = (options == null || options.ignoreSingleUnsyncedLine);
        if (checkSingleUnsynced && !mtrkRanges.isEmpty()) {
            boolean anyValidWb = false;
            boolean anyLyric = false;
            boolean anyWbCc31AfterTick0 = false;
            boolean anyLyricMultiLine = false;
            boolean anyNoteOn = false;
            boolean anyNoteAtTick0 = false;
            int totalValidWbLines = 0;
            int totalWbCc31Highlights = 0;
            int totalLyricEvents = 0;
            int totalRawTextEvents = 0;
            int totalNonMetaTextEvents = 0;
            long singleLyricTick = -1L;
            long singleRawTextTick = -1L;
            int singleRawTextTrackIdx = -1;
            long singleWbTick = -1L;
            int singleWbTrackIdx = -1;
            for (int i = 0; i < mtrkRanges.size(); i++) {
                TrackSourceInfo ti = detectTrackSources(data, mtrkRanges.get(i)[0], mtrkRanges.get(i)[1]);
                anyValidWb |= ti.hasValidWordBox;
                anyLyric |= ti.hasLyric;
                anyWbCc31AfterTick0 |= ti.hasWordBoxCc31AfterTick0;
                anyLyricMultiLine |= ti.lyricHasMultipleLines;
                anyNoteOn |= ti.hasNoteOn;
                anyNoteAtTick0 |= ti.hasNoteAtTick0;
                totalValidWbLines += ti.validWordBoxLineCount;
                totalWbCc31Highlights += ti.wordBoxCc31HighlightCount;
                totalLyricEvents += ti.lyricEventCount;
                totalRawTextEvents += ti.rawTextEventCount;
                totalNonMetaTextEvents += ti.nonMetaTextEventCount;
                if (ti.lyricEventCount == 1 && singleLyricTick < 0) {
                    singleLyricTick = ti.firstLyricTick;
                }
                if (ti.rawTextEventCount == 1 && singleRawTextTick < 0) {
                    singleRawTextTick = ti.firstRawTextTick;
                    singleRawTextTrackIdx = i;
                }
                if (ti.validWordBoxLineCount == 1 && singleWbTick < 0) {
                    singleWbTick = ti.firstValidWordBoxTick;
                    singleWbTrackIdx = i;
                }
            }
            int textTrackFilter = (smfFormat == 2) ? singleRawTextTrackIdx : -1;
            int wbTrackFilter = (smfFormat == 2) ? singleWbTrackIdx : -1;
            boolean singleUnsyncedText = !anyValidWb && !anyLyric && totalRawTextEvents == 1
                    && !(singleRawTextTick >= 0L && hasNoteOnAtTick(data, mtrkRanges, singleRawTextTick, textTrackFilter));
            boolean singleUnsyncedWb = totalValidWbLines == 1
                    && !anyWbCc31AfterTick0 && totalWbCc31Highlights <= 1
                    && !(totalWbCc31Highlights > 0 && anyNoteAtTick0)
                    && !(singleWbTick >= 0L && hasNoteOnAtTick(data, mtrkRanges, singleWbTick, wbTrackFilter))
                    && !anyLyric && totalNonMetaTextEvents == 0;
            boolean singleUnsyncedLyric = !anyValidWb && totalLyricEvents == 1
                    && !anyLyricMultiLine && totalNonMetaTextEvents == 0
                    && !anyWbCc31AfterTick0 && totalWbCc31Highlights == 0
                    && singleLyricTick == 0L && anyNoteOn && !anyNoteAtTick0;
            if (singleUnsyncedText || singleUnsyncedWb || singleUnsyncedLyric) {
                return new Result(true, fromRiff, 0, 0, 0, 0, null, null, false, false, true);
            }
        }

        boolean needsFormat0 = (smfFormat == 1)
                || (smfFormat == 0 && mtrkRanges.size() > 1)
                || (smfFormat == 2 && mtrkRanges.size() <= 1);

        if (needsFormat0) {
            byte[] mergedTrack = null;
            boolean mergeOk = true;
            if (!mtrkRanges.isEmpty()) {
                mergedTrack = (mtrkRanges.size() == 1)
                        ? Arrays.copyOfRange(data, mtrkRanges.get(0)[0], mtrkRanges.get(0)[1])
                        : mergeTracksToFormat0(data, mtrkRanges);
                if (mergedTrack == null) {
                    mergeOk = false;
                }
            }
            if (mergeOk) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
                byte[] header = Arrays.copyOfRange(data, 0, headerEnd);
                header[8] = 0;
                header[9] = 0;
                int outTracks = mtrkRanges.isEmpty() ? 0 : 1;
                header[10] = (byte) ((outTracks >> 8) & 0xFF);
                header[11] = (byte) (outTracks & 0xFF);
                out.write(header, 0, header.length);

                int lyricFixes = 0;
                int textFixes = 0;
                int crossFixes = 0;
                int tracksMod = 0;

                if (mergedTrack != null) {
                    int division = ((data[12] & 0xFF) << 8) | (data[13] & 0xFF);
                    TrackResult tr = fixTrack(mergedTrack, 0, mergedTrack.length, options, division);
                    lyricFixes = tr.lyricFixes;
                    textFixes = tr.textFixes;
                    crossFixes = tr.crossEventFixes;
                    byte[] finalTrack = tr.modified ? tr.newTrackBytes : mergedTrack;
                    tracksMod = 1;
                    out.write('M');
                    out.write('T');
                    out.write('r');
                    out.write('k');
                    writeUInt32BE(out, finalTrack.length);
                    out.write(finalTrack, 0, finalTrack.length);
                }

                for (int i = 0; i < nonMtrkChunks.size(); i++) {
                    int[] c = nonMtrkChunks.get(i);
                    out.write(data, c[0], c[1]);
                }
                if (trailingStart >= 0 && trailingStart < data.length) {
                    out.write(data, trailingStart, data.length - trailingStart);
                }

                return new Result(true, fromRiff, lyricFixes, textFixes, crossFixes, tracksMod,
                        out.toByteArray(), null, true);
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        int pos = headerEnd;
        out.write(data, 0, pos);

        int lyricFixes = 0;
        int textFixes = 0;
        int crossFixes = 0;
        int tracksMod = 0;

        while (pos + 8 <= data.length) {
            boolean isMTrk = matchesAscii(data, pos, "MTrk");
            long chunkLenLong = readUInt32BE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > data.length) {
                // Truncated chunk or trailing extra bytes: preserve verbatim
                out.write(data, pos, data.length - pos);
                pos = data.length;
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;

            if (isMTrk) {
                int division = ((data[12] & 0xFF) << 8) | (data[13] & 0xFF);
                TrackResult tr = fixTrack(data, payloadStart, payloadStart + chunkLen, options, division);
                lyricFixes += tr.lyricFixes;
                textFixes += tr.textFixes;
                crossFixes += tr.crossEventFixes;
                if (tr.modified) {
                    tracksMod++;
                    out.write('M');
                    out.write('T');
                    out.write('r');
                    out.write('k');
                    writeUInt32BE(out, tr.newTrackBytes.length);
                    out.write(tr.newTrackBytes, 0, tr.newTrackBytes.length);
                } else {
                    out.write(data, pos, 8 + chunkLen);
                }
            } else {
                // Preserve non-MTrk chunks (CASM, OTSc, FNRP, etc.) byte-for-byte
                out.write(data, pos, 8 + chunkLen);
            }

            pos = payloadStart + chunkLen;
        }

        if (pos < data.length) {
            out.write(data, pos, data.length - pos);
        }

        byte[] outBytes = (lyricFixes + textFixes > 0) ? out.toByteArray() : null;
        return new Result(true, fromRiff, lyricFixes, textFixes, crossFixes, tracksMod, outBytes, null, false);
    }

    private static final class TrackEvent {
        long deltaTime;
        boolean isTargetMeta;
        int metaType;
        boolean hasNonEmptyMetaPayload;
        boolean hasNonNewlineMetaPayload;
        byte[] payload;
        byte[] rawBody;
        boolean trailingPaired;
        boolean removed;
    }

    private static final class TrackResult {
        boolean modified;
        int lyricFixes;
        int textFixes;
        int crossEventFixes;
        byte[] newTrackBytes;
    }

    private static final class TrackSourceInfo {
        boolean hasAnyWordBox;
        boolean hasValidWordBox;
        boolean hasLyric;
        boolean hasText;
        boolean hasSolton;
        int rawTextEventCount;
        int nonMetaTextEventCount;
        long firstRawTextTick = -1L;
        int validWordBoxLineCount;
        long firstValidWordBoxTick = -1L;
        int wordBoxCc31HighlightCount;
        boolean hasWordBoxCc31AfterTick0;
        int lyricEventCount;
        boolean lyricHasMultipleLines;
        long firstLyricTick = -1L;
        boolean hasNoteOn;
        boolean hasNoteAtTick0;
    }

    public static boolean isWordBoxLyricSysEx(byte[] data, int payloadStart, int payloadLen) {
        if (data == null || payloadLen < 6 || payloadStart < 0 || payloadStart + payloadLen > data.length) {
            return false;
        }
        if ((data[payloadStart] & 0xFF) != 0x00
                || (data[payloadStart + 1] & 0xFF) != 0x20
                || (data[payloadStart + 2] & 0xFF) != 0x24
                || (data[payloadStart + 3] & 0xFF) != 0x00) {
            return false;
        }
        int cmd = data[payloadStart + 4] & 0xFF;
        return cmd >= 0x04 && cmd <= 0x07;
    }

    public static boolean isWordBoxChordSysEx(byte[] data, int payloadStart, int payloadLen) {
        if (data == null || payloadLen < 6 || payloadStart < 0 || payloadStart + payloadLen > data.length) {
            return false;
        }
        if ((data[payloadStart] & 0xFF) != 0x00
                || (data[payloadStart + 1] & 0xFF) != 0x20
                || (data[payloadStart + 2] & 0xFF) != 0x24
                || (data[payloadStart + 3] & 0xFF) != 0x00) {
            return false;
        }
        return (data[payloadStart + 4] & 0xFF) == 0x01;
    }

    public static boolean isWordBoxSyncSysEx(byte[] data, int payloadStart, int payloadLen) {
        if (data == null || payloadLen < 5 || payloadStart < 0 || payloadStart + payloadLen > data.length) {
            return false;
        }
        return (data[payloadStart] & 0xFF) == 0x00
                && (data[payloadStart + 1] & 0xFF) == 0x20
                && (data[payloadStart + 2] & 0xFF) == 0x24
                && (data[payloadStart + 3] & 0xFF) == 0x00
                && (data[payloadStart + 4] & 0xFF) == 0x08;
    }

    private static boolean isWordBoxControlSysEx(byte[] data, int payloadStart, int payloadLen) {
        if (data == null || payloadLen < 5 || payloadStart < 0 || payloadStart + payloadLen > data.length) {
            return false;
        }
        if ((data[payloadStart] & 0xFF) != 0x00
                || (data[payloadStart + 1] & 0xFF) != 0x20
                || (data[payloadStart + 2] & 0xFF) != 0x24
                || (data[payloadStart + 3] & 0xFF) != 0x00) {
            return false;
        }
        int cmd = data[payloadStart + 4] & 0xFF;
        // Preserve 0x01 (WordBox chords); drop display/page/cursor lyric control commands
        return cmd == 0x00 || cmd == 0x03 || (cmd >= 0x04 && cmd <= 0x09) || cmd == 0x44;
    }

    private static byte[] extractWordBoxTextBytes(byte[] data, int payloadStart, int payloadLen) {
        int textStart = payloadStart + 5;
        int textEnd = payloadStart + payloadLen;
        if (textEnd > textStart && (data[textEnd - 1] & 0xFF) == 0xF7) {
            textEnd--;
        }
        if (textEnd <= textStart) {
            return new byte[0];
        }
        return Arrays.copyOfRange(data, textStart, textEnd);
    }

    public static boolean isOnlyQuestionMarks(byte[] text) {
        if (text == null || text.length == 0) {
            return false;
        }
        boolean sawQuestionMark = false;
        for (int i = 0; i < text.length; i++) {
            int b = text[i] & 0xFF;
            if (b == '?') {
                sawQuestionMark = true;
            } else if (b != ' ' && b != '\t' && b != 0x00 && b != 0x0D && b != 0x0A) {
                return false;
            }
        }
        return sawQuestionMark;
    }

    private static boolean hasMeaningfulWordBoxText(byte[] text) {
        if (text == null || text.length == 0) {
            return false;
        }
        for (int i = 0; i < text.length; i++) {
            int b = text[i] & 0xFF;
            if (b != '?' && b != ' ' && b != '\t' && b != 0x00 && b != 0x0D && b != 0x0A) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNoteOnAtTick(byte[] data, List<int[]> mtrkRanges, long targetTick, int trackIdxFilter) {
        for (int i = 0; i < mtrkRanges.size(); i++) {
            if (trackIdxFilter >= 0 && i != trackIdxFilter) {
                continue;
            }
            int pos = mtrkRanges.get(i)[0];
            int end = mtrkRanges.get(i)[1];
            int runningStatus = 0;
            long absTick = 0L;
            while (pos < end) {
                VlqResult delta = readVlq(data, pos, end);
                if (!delta.ok) {
                    break;
                }
                absTick += delta.value;
                if (absTick > targetTick) {
                    break;
                }
                pos = delta.nextPos;
                if (pos >= end) {
                    break;
                }
                int b = data[pos] & 0xFF;
                if (b == 0xFF) {
                    if (pos + 2 >= end) {
                        break;
                    }
                    VlqResult lenRes = readVlq(data, pos + 2, end);
                    if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                        break;
                    }
                    pos = lenRes.nextPos + (int) lenRes.value;
                } else if (b == 0xF0 || b == 0xF7) {
                    runningStatus = 0;
                    VlqResult lenRes = readVlq(data, pos + 1, end);
                    if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                        break;
                    }
                    pos = lenRes.nextPos + (int) lenRes.value;
                } else if (b >= 0x80 && b <= 0xEF) {
                    runningStatus = b;
                    int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                    if (pos + 1 + dataBytes > end) {
                        break;
                    }
                    if (absTick == targetTick && (b & 0xF0) == 0x90 && (b & 0x0F) != 9 && (data[pos + 2] & 0xFF) > 0) {
                        return true;
                    }
                    pos += 1 + dataBytes;
                } else if (b < 0x80) {
                    if (runningStatus < 0x80 || runningStatus > 0xEF) {
                        break;
                    }
                    int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                    if (pos + dataBytes > end) {
                        break;
                    }
                    if (absTick == targetTick && (runningStatus & 0xF0) == 0x90 && (runningStatus & 0x0F) != 9 && (data[pos + 1] & 0xFF) > 0) {
                        return true;
                    }
                    pos += dataBytes;
                } else {
                    break;
                }
            }
        }
        return false;
    }

    private static boolean hasMultipleTextLines(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return false;
        }
        int nonEmptyLines = 0;
        boolean curHasVisible = false;
        for (int i = 0; i < payload.length; i++) {
            byte b = payload[i];
            if (isNewline(b)) {
                if (curHasVisible) {
                    nonEmptyLines++;
                    if (nonEmptyLines >= 2) {
                        return true;
                    }
                    curHasVisible = false;
                }
            } else if (!isBlankSeparator(b)) {
                curHasVisible = true;
            }
        }
        if (curHasVisible) {
            nonEmptyLines++;
        }
        return nonEmptyLines >= 2;
    }

    private static boolean isSoftKaraokeMetadata(int metaType, byte[] payload) {
        if (metaType != META_TEXT || payload == null || payload.length < 2) {
            return false;
        }
        String text = new String(payload, MIDI_TEXT_CHARSET).trim();
        return text.length() >= 2 && text.charAt(0) == '@' && Character.isLetter(text.charAt(1));
    }

    private static TrackSourceInfo detectTrackSources(byte[] data, int start, int end) {
        TrackSourceInfo info = new TrackSourceInfo();
        int pos = start;
        int runningStatus = 0;
        long absTick = 0L;
        String trackName = null;
        List<byte[]> textPayloads = new ArrayList<byte[]>();

        while (pos < end) {
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                break;
            }
            absTick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                break;
            }
            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    break;
                }
                int metaType = data[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                if (metaType == 0x03 && trackName == null) {
                    trackName = new String(data, payloadStart, nextPos - payloadStart, MIDI_TEXT_CHARSET).trim();
                } else if (metaType == META_LYRIC) {
                    byte[] pay = Arrays.copyOfRange(data, payloadStart, nextPos);
                    if (!isChordEvent(trackName, metaType, pay, false)) {
                        info.hasLyric = true;
                        if (hasVisibleText(pay)) {
                            info.lyricEventCount++;
                            if (info.firstLyricTick < 0L) {
                                info.firstLyricTick = absTick;
                            }
                            if (hasMultipleTextLines(pay)) {
                                info.lyricHasMultipleLines = true;
                            }
                        }
                        if (pay.length >= 2 && pay[0] == '<' && isWin1252Letter(pay[1] & 0xFF)) {
                            info.hasSolton = true;
                        }
                    }
                } else if (metaType == META_TEXT) {
                    info.rawTextEventCount++;
                    if (info.firstRawTextTick < 0L) {
                        info.firstRawTextTick = absTick;
                    }
                    byte[] pay = Arrays.copyOfRange(data, payloadStart, nextPos);
                    if (!isSoftKaraokeMetadata(metaType, pay) && !isChordEvent(trackName, metaType, pay, false)) {
                        textPayloads.add(pay);
                        if (hasVisibleText(pay)) {
                            info.nonMetaTextEventCount++;
                        }
                    }
                }
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                if (b == 0xF0 && isWordBoxLyricSysEx(data, payloadStart, payloadLen)) {
                    info.hasAnyWordBox = true;
                    byte[] wbText = extractWordBoxTextBytes(data, payloadStart, payloadLen);
                    if (hasMeaningfulWordBoxText(wbText)) {
                        info.hasValidWordBox = true;
                        info.validWordBoxLineCount++;
                        if (info.firstValidWordBoxTick < 0L) {
                            info.firstValidWordBoxTick = absTick;
                        }
                    }
                }
                pos = payloadStart + payloadLen;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                if (b == 0xB0 && (data[pos + 1] & 0xFF) == 0x1F) {
                    int val = data[pos + 2] & 0xFF;
                    if (val > 0 && val < 127) {
                        info.wordBoxCc31HighlightCount++;
                        if (absTick > 0L) {
                            info.hasWordBoxCc31AfterTick0 = true;
                        }
                    }
                } else if ((b & 0xF0) == 0x90 && (b & 0x0F) != 9 && (data[pos + 2] & 0xFF) > 0) {
                    info.hasNoteOn = true;
                    if (absTick == 0L) {
                        info.hasNoteAtTick0 = true;
                    }
                }
                pos += 1 + dataBytes;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                if (pos + dataBytes > end) {
                    break;
                }
                if (runningStatus == 0xB0 && (data[pos] & 0xFF) == 0x1F) {
                    int val = data[pos + 1] & 0xFF;
                    if (val > 0 && val < 127) {
                        info.wordBoxCc31HighlightCount++;
                        if (absTick > 0L) {
                            info.hasWordBoxCc31AfterTick0 = true;
                        }
                    }
                } else if ((runningStatus & 0xF0) == 0x90 && (runningStatus & 0x0F) != 9 && (data[pos + 1] & 0xFF) > 0) {
                    info.hasNoteOn = true;
                    if (absTick == 0L) {
                        info.hasNoteAtTick0 = true;
                    }
                }
                pos += dataBytes;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                pos += 1 + dataBytes;
            }
        }

        // If Lyrics exist, check whether FF 01 is purely a chord track (like Bersani - Cattiva.kar)
        if (!textPayloads.isEmpty()) {
            boolean textIsOnlyChords = false;
            if (info.hasLyric || info.hasValidWordBox) {
                int nonSingleChordText = 0;
                for (int i = 0; i < textPayloads.size(); i++) {
                    if (hasVisibleText(textPayloads.get(i))
                            && !isChordEvent(trackName, META_TEXT, textPayloads.get(i), true)) {
                        nonSingleChordText++;
                    }
                }
                if (nonSingleChordText == 0) {
                    textIsOnlyChords = true;
                }
            }
            if (!textIsOnlyChords) {
                info.hasText = true;
            }
        }
        return info;
    }

    private static InputLyricSource resolveInputSource(Options options, TrackSourceInfo info) {
        InputLyricSource req = (options != null && options.inputSource != null)
                ? options.inputSource : InputLyricSource.AUTO;
        if (req != InputLyricSource.AUTO) {
            InputLyricSource base = baseInputChannel(req);
            if (base == InputLyricSource.WORDBOX) {
                return info.hasValidWordBox ? req : null;
            }
            if (base == InputLyricSource.LYRIC) {
                return (options.fixLyric && info.hasLyric) ? req : null;
            }
            if (base == InputLyricSource.TEXT) {
                return (options.fixText && info.hasText) ? req : null;
            }
        }
        // AUTO priority: WORDBOX (excluding '?' only) -> LYRIC (FF 05) -> TEXT (FF 01)
        if (info.hasValidWordBox) {
            return InputLyricSource.WORDBOX;
        }
        if (options.fixLyric && info.hasLyric) {
            return InputLyricSource.LYRIC;
        }
        if (options.fixText && info.hasText) {
            return InputLyricSource.TEXT;
        }
        return null;
    }

    private static OutputLyricFormat resolveOutputFormat(Options options, InputLyricSource resolvedInput) {
        if (resolvedInput == null) {
            return null;
        }
        OutputLyricFormat req = (options != null && options.outputFormat != null)
                ? options.outputFormat : OutputLyricFormat.KEEP;
        if (req != OutputLyricFormat.KEEP) {
            return req;
        }
        if (resolvedInput == InputLyricSource.WORDBOX) {
            return OutputLyricFormat.WORDBOX;
        }
        if (resolvedInput == InputLyricSource.SOFT_KARAOKE) {
            return OutputLyricFormat.SOFT_KARAOKE;
        }
        if (resolvedInput == InputLyricSource.TUNE1000) {
            return OutputLyricFormat.TUNE1000;
        }
        if (resolvedInput == InputLyricSource.SOLTON) {
            return OutputLyricFormat.SOLTON;
        }
        if (resolvedInput == InputLyricSource.GENERALMUSIC_WX) {
            return OutputLyricFormat.GENERALMUSIC_WX;
        }
        if (resolvedInput == InputLyricSource.YAMAHA_XF) {
            return OutputLyricFormat.YAMAHA_XF;
        }
        if (resolvedInput == InputLyricSource.TEXT) {
            return OutputLyricFormat.TEXT;
        }
        return OutputLyricFormat.LYRIC;
    }

    private static byte[] normalizeTrackSourcesForFix(byte[] data, int start, int end,
                                                      InputLyricSource resolvedIn,
                                                      OutputLyricFormat resolvedOut,
                                                      int targetMetaType) {
        InputLyricSource baseIn = baseInputChannel(resolvedIn);
        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start + 32);
        int pos = start;
        int runningStatus = 0;
        int emittedRunningStatus = 0;
        long pendingDelta = 0;
        String trackName = null;
        boolean textIsPureChords = false;
        if (baseIn == InputLyricSource.LYRIC || baseIn == InputLyricSource.WORDBOX) {
            // Check if FF 01 is purely chords so we never accidentally remove single-letter chords
            TrackSourceInfo check = detectTrackSources(data, start, end);
            textIsPureChords = !check.hasText;
        }

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                if (pendingDelta > 0) {
                    // Best effort: preserve unparsed tail verbatim
                }
                out.write(data, eventStart, end - eventStart);
                return out.toByteArray();
            }
            pos = delta.nextPos;
            if (pos >= end) {
                out.write(data, eventStart, end - eventStart);
                return out.toByteArray();
            }
            long curDelta = delta.value + pendingDelta;

            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int metaType = data[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                if (metaType == 0x03 && trackName == null) {
                    trackName = new String(data, payloadStart, nextPos - payloadStart, MIDI_TEXT_CHARSET).trim();
                }

                boolean isLyricEv = (metaType == META_LYRIC);
                boolean isTextEv = (metaType == META_TEXT);
                if (isLyricEv || isTextEv) {
                    byte[] pay = Arrays.copyOfRange(data, payloadStart, nextPos);
                    boolean isChord = isChordEvent(trackName, metaType, pay, textIsPureChords && isTextEv);
                    boolean isMetaHeader = isSoftKaraokeMetadata(metaType, pay);
                    if (!isChord && !isMetaHeader) {
                        boolean keep = (isLyricEv && baseIn == InputLyricSource.LYRIC)
                                || (isTextEv && baseIn == InputLyricSource.TEXT);
                        if (!keep) {
                            pendingDelta = curDelta;
                            pos = nextPos;
                            continue;
                        }
                        // Emit converted to targetMetaType
                        writeVlq(out, curDelta);
                        out.write(0xFF);
                        out.write(targetMetaType);
                        writeVlq(out, pay.length);
                        out.write(pay, 0, pay.length);
                        emittedRunningStatus = 0;
                        pendingDelta = 0;
                        pos = nextPos;
                        continue;
                    }
                }
                writeVlq(out, curDelta);
                out.write(data, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pendingDelta = 0;
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;

                if (b == 0xF0 && isWordBoxLyricSysEx(data, payloadStart, payloadLen)) {
                    if (baseIn == InputLyricSource.WORDBOX) {
                        byte[] wbText = extractWordBoxTextBytes(data, payloadStart, payloadLen);
                        if (wbText.length > 0 && !isOnlyQuestionMarks(wbText)) {
                            writeVlq(out, curDelta);
                            out.write(0xFF);
                            out.write(targetMetaType);
                            writeVlq(out, wbText.length);
                            out.write(wbText, 0, wbText.length);
                            emittedRunningStatus = 0;
                            pendingDelta = 0;
                            pos = nextPos;
                            continue;
                        }
                    }
                    // Drop non-selected or empty/'?' WordBox lyric SysEx
                    pendingDelta = curDelta;
                    pos = nextPos;
                    continue;
                }
                if (b == 0xF0 && resolvedOut != OutputLyricFormat.WORDBOX
                        && isWordBoxControlSysEx(data, payloadStart, payloadLen)
                        && !(baseIn == InputLyricSource.WORDBOX && isWordBoxSyncSysEx(data, payloadStart, payloadLen))) {
                    pendingDelta = curDelta;
                    pos = nextPos;
                    continue;
                }

                writeVlq(out, curDelta);
                out.write(data, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pendingDelta = 0;
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, curDelta);
                out.write(data, pos, nextPos - pos);
                emittedRunningStatus = b;
                pendingDelta = 0;
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, curDelta);
                if (emittedRunningStatus != runningStatus) {
                    out.write(runningStatus);
                    emittedRunningStatus = runningStatus;
                }
                out.write(data, pos, nextPos - pos);
                pendingDelta = 0;
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, curDelta);
                out.write(data, pos, nextPos - pos);
                if (b < 0xF8) {
                    emittedRunningStatus = 0;
                }
                pendingDelta = 0;
                pos = nextPos;
            }
        }
        return out.toByteArray();
    }

    private static void writeWordBoxLyricSysEx(ByteArrayOutputStream out, int cmd, byte[] pay) {
        int c = (cmd >= 0x04 && cmd <= 0x07) ? cmd : 0x04;
        byte[] p = (pay != null) ? pay : new byte[0];
        out.write(0xF0);
        writeVlq(out, 5 + p.length + 1);
        out.write(0x00);
        out.write(0x20);
        out.write(0x24);
        out.write(0x00);
        out.write(c);
        out.write(p, 0, p.length);
        out.write(0xF7);
    }

    private static void writeWordBoxSyncSysEx(ByteArrayOutputStream out) {
        out.write(0xF0);
        writeVlq(out, 6);
        out.write(0x00);
        out.write(0x20);
        out.write(0x24);
        out.write(0x00);
        out.write(0x08);
        out.write(0xF7);
    }

    private static boolean hasWordBoxSyncSysEx(byte[] trackBytes) {
        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        while (pos < end) {
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                break;
            }
            pos = delta.nextPos;
            if (pos >= end) {
                break;
            }
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    break;
                }
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                pos = lenRes.nextPos + (int) lenRes.value;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                if (b == 0xF0 && isWordBoxControlSysEx(trackBytes, payloadStart, payloadLen)
                        && payloadLen >= 5 && (trackBytes[payloadStart + 4] & 0xFF) == 0x08) {
                    return true;
                }
                pos = payloadStart + payloadLen;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                pos += 1 + dataBytes;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                if (pos + dataBytes > end) {
                    break;
                }
                pos += dataBytes;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                pos += 1 + dataBytes;
            }
        }
        return false;
    }

    private static final class TimedRawEvent {
        final long tick;
        final int seq;
        final byte[] raw;

        TimedRawEvent(long tick, int seq, byte[] raw) {
            this.tick = tick;
            this.seq = seq;
            this.raw = raw;
        }
    }

    private static final class WbPendingLine {
        final long lineTick;
        final byte[] pay;
        final List<Long> sylTicks;
        final List<Integer> sylCharEnds;

        WbPendingLine(long lineTick, byte[] pay, List<Long> sylTicks, List<Integer> sylCharEnds) {
            this.lineTick = lineTick;
            this.pay = pay;
            this.sylTicks = sylTicks;
            this.sylCharEnds = sylCharEnds;
        }
    }

    private static byte[] convertMetaLyricsToWordBox(byte[] trackBytes, int sourceMetaType) {
        List<TimedRawEvent> outEvents = new ArrayList<TimedRawEvent>();
        List<WbPendingLine> wbLines = new ArrayList<WbPendingLine>();
        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        long absTick = 0;
        int seq = 0;
        boolean hasWbInitHeader = false;

        ByteArrayOutputStream curLine = new ByteArrayOutputStream();
        List<Long> lineSyllableTicks = new ArrayList<Long>();
        List<Integer> lineSyllableCharEnds = new ArrayList<Integer>();
        long curLineTick = -1L;

        while (pos < end) {
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                return trackBytes;
            }
            absTick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                return trackBytes;
            }
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    return trackBytes;
                }
                int metaType = trackBytes[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    return trackBytes;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                if (metaType == 0x2F) {
                    if (curLine.size() > 0) {
                        collectWordBoxLine(wbLines, curLine, curLineTick,
                                lineSyllableTicks, lineSyllableCharEnds, false);
                        curLineTick = -1L;
                    }
                    outEvents.add(new TimedRawEvent(absTick, Integer.MAX_VALUE,
                            Arrays.copyOfRange(trackBytes, pos, nextPos)));
                    pos = nextPos;
                    continue;
                }
                if (metaType == META_TEXT || metaType == META_LYRIC) {
                    byte[] pay = Arrays.copyOfRange(trackBytes, payloadStart, nextPos);
                    if (isChordEvent(null, metaType, pay, metaType == META_TEXT && sourceMetaType == META_LYRIC)) {
                        String cleanChord = formatChordForOutput(new String(pay, MIDI_TEXT_CHARSET), OutputLyricFormat.WORDBOX);
                        if (!cleanChord.isEmpty()) {
                            ByteArrayOutputStream cb = new ByteArrayOutputStream();
                            writeWordBoxChordSysEx(cb, cleanChord.getBytes(MIDI_TEXT_CHARSET));
                            outEvents.add(new TimedRawEvent(absTick, seq++, cb.toByteArray()));
                            pos = nextPos;
                            continue;
                        }
                    } else if (metaType == sourceMetaType && !isSoftKaraokeMetadata(metaType, pay)) {
                        int sylStartLen = curLine.size();
                        for (int k = 0; k < pay.length; k++) {
                            byte pb = pay[k];
                            if (isNewline(pb)) {
                                if (curLine.size() > sylStartLen) {
                                    lineSyllableTicks.add(Long.valueOf(absTick));
                                    lineSyllableCharEnds.add(Integer.valueOf(curLine.size()));
                                }
                                if (curLine.size() > 0) {
                                    collectWordBoxLine(wbLines, curLine, curLineTick,
                                            lineSyllableTicks, lineSyllableCharEnds, true);
                                    curLineTick = -1L;
                                }
                                sylStartLen = 0;
                            } else {
                                if (curLineTick < 0) {
                                    curLineTick = absTick;
                                }
                                curLine.write(pb);
                            }
                        }
                        if (curLine.size() > sylStartLen) {
                            lineSyllableTicks.add(Long.valueOf(absTick));
                            lineSyllableCharEnds.add(Integer.valueOf(curLine.size()));
                        }
                        pos = nextPos;
                        continue;
                    }
                }
                outEvents.add(new TimedRawEvent(absTick, seq++, Arrays.copyOfRange(trackBytes, pos, nextPos)));
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    return trackBytes;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                if (b == 0xF0 && isWordBoxSyncSysEx(trackBytes, payloadStart, payloadLen)) {
                    // Regenerated cleanly per line
                    pos = nextPos;
                    continue;
                }
                if (b == 0xF0 && isWordBoxChordSysEx(trackBytes, payloadStart, payloadLen)) {
                    String rawChord = new String(
                            extractWordBoxTextBytes(trackBytes, payloadStart, payloadLen), MIDI_TEXT_CHARSET);
                    String cleanChord = formatChordForOutput(rawChord, OutputLyricFormat.WORDBOX);
                    if (!cleanChord.isEmpty()) {
                        ByteArrayOutputStream cb = new ByteArrayOutputStream();
                        writeWordBoxChordSysEx(cb, cleanChord.getBytes(MIDI_TEXT_CHARSET));
                        outEvents.add(new TimedRawEvent(absTick, seq++, cb.toByteArray()));
                        pos = nextPos;
                        continue;
                    }
                }
                if (b == 0xF0 && isWordBoxControlSysEx(trackBytes, payloadStart, payloadLen)
                        && payloadLen >= 5 && (trackBytes[payloadStart + 4] & 0xFF) == 0x00) {
                    hasWbInitHeader = true;
                }
                outEvents.add(new TimedRawEvent(absTick, seq++, Arrays.copyOfRange(trackBytes, pos, nextPos)));
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                if (b == 0xB0 && dataBytes == 2 && (trackBytes[pos + 1] & 0xFF) == 0x1F) {
                    // Strip stale CC 31 syllable highlight; regenerated cleanly per syllable
                    pos = nextPos;
                    continue;
                }
                outEvents.add(new TimedRawEvent(absTick, seq++, Arrays.copyOfRange(trackBytes, pos, nextPos)));
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    return trackBytes;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                if (runningStatus == 0xB0 && dataBytes == 2 && (trackBytes[pos] & 0xFF) == 0x1F) {
                    pos = nextPos;
                    continue;
                }
                byte[] full = new byte[1 + dataBytes];
                full[0] = (byte) runningStatus;
                System.arraycopy(trackBytes, pos, full, 1, dataBytes);
                outEvents.add(new TimedRawEvent(absTick, seq++, full));
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                outEvents.add(new TimedRawEvent(absTick, seq++, Arrays.copyOfRange(trackBytes, pos, nextPos)));
                pos = nextPos;
            }
        }
        if (curLine.size() > 0) {
            collectWordBoxLine(wbLines, curLine, curLineTick,
                    lineSyllableTicks, lineSyllableCharEnds, false);
        }

        // Emit M-Live WORDBOX header + 4-line pages (00 04..07) + per-line 00 08 sync + per-syllable B0 1F highlights
        if (!wbLines.isEmpty()) {
            if (!hasWbInitHeader) {
                long initTick = Math.max(0L, wbLines.get(0).lineTick - 15L);
                outEvents.add(new TimedRawEvent(initTick, seq++, buildWordBoxControlSysEx(0x44)));
                outEvents.add(new TimedRawEvent(initTick, seq++, buildWordBoxControlSysEx(0x03)));
                outEvents.add(new TimedRawEvent(initTick, seq++, buildWordBoxControlSysEx(0x00)));
            }
            long prevPageEndTick = 0L;
            for (int p = 0; p < wbLines.size(); p += 4) {
                int pageEnd = Math.min(p + 4, wbLines.size());
                long firstLineTick = Math.max(0L, wbLines.get(p).lineTick);
                long pageTick = Math.max(prevPageEndTick, Math.max(0L, firstLineTick - 5L));
                if (pageTick > firstLineTick) {
                    pageTick = firstLineTick;
                }
                for (int k = p; k < pageEnd; k++) {
                    int cmd = 0x04 + (k - p);
                    ByteArrayOutputStream lb = new ByteArrayOutputStream();
                    writeWordBoxLyricSysEx(lb, cmd, wbLines.get(k).pay);
                    outEvents.add(new TimedRawEvent(pageTick, seq++, lb.toByteArray()));
                }
                long pageLastTick = pageTick;
                for (int k = p; k < pageEnd; k++) {
                    WbPendingLine line = wbLines.get(k);
                    if (!hasVisibleText(line.pay)) {
                        continue;
                    }
                    long lt = Math.max(pageTick, line.lineTick);
                    outEvents.add(new TimedRawEvent(lt, seq++, new byte[]{(byte) 0xB0, (byte) 0x1F, (byte) 0x00}));
                    ByteArrayOutputStream sb = new ByteArrayOutputStream();
                    writeWordBoxSyncSysEx(sb);
                    outEvents.add(new TimedRawEvent(lt, seq++, sb.toByteArray()));
                    if (lt > pageLastTick) {
                        pageLastTick = lt;
                    }
                    for (int s = 0; s < line.sylTicks.size(); s++) {
                        long st = Math.max(lt, line.sylTicks.get(s).longValue());
                        int endChar = Math.min(126, Math.max(1, line.sylCharEnds.get(s).intValue()));
                        outEvents.add(new TimedRawEvent(st, seq++, new byte[]{(byte) 0xB0, (byte) 0x1F, (byte) endChar}));
                        if (st > pageLastTick) {
                            pageLastTick = st;
                        }
                    }
                }
                prevPageEndTick = pageLastTick;
            }
        }

        Collections.sort(outEvents, new Comparator<TimedRawEvent>() {
            @Override
            public int compare(TimedRawEvent a, TimedRawEvent b) {
                if (a.tick != b.tick) {
                    return a.tick < b.tick ? -1 : 1;
                }
                return Integer.compare(a.seq, b.seq);
            }
        });

        ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length + 64);
        long prevTick = 0;
        for (TimedRawEvent ev : outEvents) {
            long dt = Math.max(0L, ev.tick - prevTick);
            writeVlq(out, dt);
            out.write(ev.raw, 0, ev.raw.length);
            prevTick = ev.tick;
        }
        return out.toByteArray();
    }

    private static byte[] buildWordBoxControlSysEx(int cmd) {
        return new byte[]{(byte) 0xF0, 0x06, 0x00, 0x20, 0x24, 0x00, (byte) (cmd & 0x7F), (byte) 0xF7};
    }

    private static void collectWordBoxLine(List<WbPendingLine> wbLines,
                                           ByteArrayOutputStream curLine,
                                           long lineTick,
                                           List<Long> lineSyllableTicks,
                                           List<Integer> lineSyllableCharEnds,
                                           boolean appendCr) {
        if (appendCr) {
            curLine.write(CR);
        }
        byte[] pay = curLine.toByteArray();
        curLine.reset();
        wbLines.add(new WbPendingLine(
                Math.max(0L, lineTick),
                pay,
                new ArrayList<Long>(lineSyllableTicks),
                new ArrayList<Integer>(lineSyllableCharEnds)));
        lineSyllableTicks.clear();
        lineSyllableCharEnds.clear();
    }

    private static final class WbScanEvent {
        long tick;
        int order;
        byte[] raw;
        boolean isLine;
        byte[] lineBytes;
        boolean isSync;
        boolean isCc31;
        int cc31Val;
        boolean dropped;
        List<WbScanEvent> highlights;
    }

    /**
     * Espande le righe WORDBOX (già convertite in FF 05/01 da normalizeTrackSourcesForFix)
     * in sillabe individuali usando gli eventi CC 31 (B0 1F) di evidenziazione karaoke
     * associati tramite 00 08 (o in sequenza diretta), preservando timing e sillabazione
     * in round-trip e conversioni verso altri formati.
     */
    private static byte[] expandWordBoxLinesFromTrack(byte[] trackBytes, int targetMetaType, boolean keepWordBoxSync) {
        List<WbScanEvent> list = new ArrayList<WbScanEvent>();
        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        long absTick = 0;
        int order = 0;
        boolean anyCc31 = false;
        boolean anySync = false;

        while (pos < end) {
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                return trackBytes;
            }
            absTick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                return trackBytes;
            }
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    return trackBytes;
                }
                int metaType = trackBytes[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    return trackBytes;
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                WbScanEvent ev = new WbScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                if (metaType == targetMetaType && lenRes.value > 0) {
                    byte[] pay = Arrays.copyOfRange(trackBytes, payloadStart, nextPos);
                    if (hasVisibleText(pay) && !isChordEvent(null, metaType, pay, false)) {
                        ev.isLine = true;
                        ev.lineBytes = pay;
                    }
                }
                list.add(ev);
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    return trackBytes;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                WbScanEvent ev = new WbScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                if (b == 0xF0 && isWordBoxSyncSysEx(trackBytes, payloadStart, payloadLen)) {
                    ev.isSync = true;
                    anySync = true;
                }
                list.add(ev);
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                WbScanEvent ev = new WbScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                if (b == 0xB0 && dataBytes == 2 && (trackBytes[pos + 1] & 0xFF) == 0x1F) {
                    ev.isCc31 = true;
                    ev.cc31Val = trackBytes[pos + 2] & 0xFF;
                    anyCc31 = true;
                }
                list.add(ev);
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    return trackBytes;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                byte[] full = new byte[1 + dataBytes];
                full[0] = (byte) runningStatus;
                System.arraycopy(trackBytes, pos, full, 1, dataBytes);
                WbScanEvent ev = new WbScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = full;
                if (runningStatus == 0xB0 && dataBytes == 2 && (trackBytes[pos] & 0xFF) == 0x1F) {
                    ev.isCc31 = true;
                    ev.cc31Val = trackBytes[pos + 1] & 0xFF;
                    anyCc31 = true;
                }
                list.add(ev);
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                WbScanEvent ev = new WbScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                list.add(ev);
                pos = nextPos;
            }
        }

        if (!anyCc31) {
            if (keepWordBoxSync || !anySync) {
                return trackBytes;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length);
            long prevTick = 0;
            for (WbScanEvent ev : list) {
                if (ev.isSync) {
                    continue;
                }
                writeVlq(out, Math.max(0L, ev.tick - prevTick));
                out.write(ev.raw, 0, ev.raw.length);
                prevTick = ev.tick;
            }
            return out.toByteArray();
        }

        // Pair queued lines with 00 08 syncs (or directly if no 00 08) and attach B0 1F highlights
        java.util.ArrayDeque<WbScanEvent> queue = new java.util.ArrayDeque<WbScanEvent>();
        WbScanEvent activeLine = null;
        for (int i = 0; i < list.size(); i++) {
            WbScanEvent ev = list.get(i);
            if (ev.isLine) {
                if (anySync) {
                    queue.addLast(ev);
                } else {
                    activeLine = ev;
                }
            } else if (ev.isSync) {
                if (!queue.isEmpty()) {
                    activeLine = queue.removeFirst();
                } else {
                    activeLine = null;
                }
                if (!keepWordBoxSync) {
                    ev.dropped = true;
                }
            } else if (ev.isCc31) {
                if (ev.cc31Val == 0 || ev.cc31Val == 127) {
                    ev.dropped = true;
                    if (ev.cc31Val == 127) {
                        activeLine = null;
                    }
                } else if (activeLine != null) {
                    if (activeLine.highlights == null) {
                        activeLine.highlights = new ArrayList<WbScanEvent>();
                    }
                    activeLine.highlights.add(ev);
                }
            }
        }

        boolean expandedAny = false;
        for (int i = 0; i < list.size(); i++) {
            WbScanEvent ev = list.get(i);
            if (!ev.isLine || ev.highlights == null || ev.highlights.isEmpty()) {
                continue;
            }
            byte[] full = ev.lineBytes;
            int visLen = full.length;
            while (visLen > 0 && isNewline(full[visLen - 1])) {
                visLen--;
            }
            if (visLen == 0) {
                continue;
            }
            boolean hasTrailingNl = (visLen < full.length);
            expandedAny = true;
            ev.dropped = true;
            int consumed = 0;
            List<WbScanEvent> hls = ev.highlights;
            for (int h = 0; h < hls.size(); h++) {
                WbScanEvent hl = hls.get(h);
                int targetEnd = Math.min(hl.cc31Val, visLen);
                if (h == hls.size() - 1 && targetEnd < visLen) {
                    targetEnd = visLen;
                }
                if (targetEnd <= consumed) {
                    hl.dropped = true;
                    continue;
                }
                boolean isLast = (targetEnd >= visLen);
                int extra = (isLast && hasTrailingNl) ? 1 : 0;
                ByteArrayOutputStream np = new ByteArrayOutputStream((targetEnd - consumed) + extra);
                np.write(full, consumed, targetEnd - consumed);
                if (extra > 0) {
                    np.write(CR);
                }
                byte[] pay = np.toByteArray();
                ByteArrayOutputStream metaRaw = new ByteArrayOutputStream(pay.length + 6);
                metaRaw.write(0xFF);
                metaRaw.write(targetMetaType);
                writeVlq(metaRaw, pay.length);
                metaRaw.write(pay, 0, pay.length);
                hl.raw = metaRaw.toByteArray();
                hl.isCc31 = false;
                consumed = targetEnd;
            }
        }

        if (!expandedAny && keepWordBoxSync) {
            return trackBytes;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length + 64);
        long prevTick = 0;
        for (WbScanEvent ev : list) {
            if (ev.dropped) {
                continue;
            }
            writeVlq(out, Math.max(0L, ev.tick - prevTick));
            out.write(ev.raw, 0, ev.raw.length);
            prevTick = ev.tick;
        }
        return out.toByteArray();
    }

    private static void writeWordBoxChordSysEx(ByteArrayOutputStream out, byte[] pay) {
        byte[] p = (pay != null) ? pay : new byte[0];
        out.write(0xF0);
        writeVlq(out, 5 + p.length + 1);
        out.write(0x00);
        out.write(0x20);
        out.write(0x24);
        out.write(0x00);
        out.write(0x01);
        out.write(p, 0, p.length);
        out.write(0xF7);
    }

    private static String stripChordWrappers(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace("\r", "").replace("\n", "").replace("\0", "").trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() >= 3) {
            s = s.substring(1, s.length() - 1).trim();
        }
        while (s.length() >= 2 && (s.charAt(0) == '%' || s.charAt(0) == '^' || s.charAt(0) == '~' || s.charAt(0) == '\u00a7')) {
            s = s.substring(1).trim();
        }
        return s;
    }

    private static boolean isExplicitlyMarkedChord(byte[] payload) {
        if (payload == null || payload.length < 2) {
            return false;
        }
        String raw = new String(payload, MIDI_TEXT_CHARSET)
                .replace("\r", "").replace("\n", "").replace("\0", "").trim();
        if (raw.length() < 2) {
            return false;
        }
        if (raw.startsWith("[") && raw.endsWith("]") && raw.length() >= 3) {
            return isChordSequence(raw.substring(1, raw.length() - 1).trim(), true);
        }
        char c0 = raw.charAt(0);
        if (c0 == '%' || c0 == '^' || c0 == '~' || c0 == '\u00a7') {
            return isChordSequence(raw.substring(1).trim(), true);
        }
        return false;
    }

    private static byte[] convertMetaLyricsToSoftKaraoke(byte[] trackBytes) {
        boolean hasKarHeader = false;
        {
            int p = 0;
            int e = trackBytes.length;
            int rs = 0;
            while (p < e) {
                VlqResult d = readVlq(trackBytes, p, e);
                if (!d.ok) break;
                p = d.nextPos;
                if (p >= e) break;
                int b = trackBytes[p] & 0xFF;
                if (b == 0xFF) {
                    if (p + 2 >= e) break;
                    int mt = trackBytes[p + 1] & 0xFF;
                    VlqResult lr = readVlq(trackBytes, p + 2, e);
                    if (!lr.ok || lr.value < 0 || lr.nextPos + lr.value > e) break;
                    int ps = lr.nextPos;
                    int pl = (int) lr.value;
                    if (mt == META_TEXT && pl >= 2 && trackBytes[ps] == '@'
                            && (trackBytes[ps + 1] == 'K' || trackBytes[ps + 1] == 'k')) {
                        hasKarHeader = true;
                        break;
                    }
                    p = ps + pl;
                } else if (b == 0xF0 || b == 0xF7) {
                    rs = 0;
                    VlqResult lr = readVlq(trackBytes, p + 1, e);
                    if (!lr.ok || lr.value < 0 || lr.nextPos + lr.value > e) break;
                    p = lr.nextPos + (int) lr.value;
                } else if (b >= 0x80 && b <= 0xEF) {
                    rs = b;
                    int db = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                    if (p + 1 + db > e) break;
                    p += 1 + db;
                } else if (b < 0x80) {
                    if (rs < 0x80 || rs > 0xEF) break;
                    int db = (rs >= 0xC0 && rs <= 0xDF) ? 1 : 2;
                    if (p + db > e) break;
                    p += db;
                } else {
                    if (b < 0xF8) rs = 0;
                    int db = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                    if (p + 1 + db > e) break;
                    p += 1 + db;
                }
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length + 64);
        if (!hasKarHeader) {
            byte[] kHdr = "@KMIDI KARAOKE FILE".getBytes(MIDI_TEXT_CHARSET);
            byte[] vHdr = "@V0100".getBytes(MIDI_TEXT_CHARSET);
            writeVlq(out, 0);
            out.write(0xFF);
            out.write(META_TEXT);
            writeVlq(out, kHdr.length);
            out.write(kHdr, 0, kHdr.length);
            writeVlq(out, 0);
            out.write(0xFF);
            out.write(META_TEXT);
            writeVlq(out, vHdr.length);
            out.write(vHdr, 0, vHdr.length);
        }

        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        int emittedRunningStatus = 0;
        long pendingDelta = 0;
        boolean pendingBreak = false;
        int lineInParagraph = 0;
        boolean seenFirstLyric = false;

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                out.write(trackBytes, eventStart, end - eventStart);
                return out.toByteArray();
            }
            pos = delta.nextPos;
            if (pos >= end) {
                out.write(trackBytes, eventStart, end - eventStart);
                return out.toByteArray();
            }
            long curDelta = delta.value + pendingDelta;
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int metaType = trackBytes[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                if (metaType == META_TEXT) {
                    byte[] pay = Arrays.copyOfRange(trackBytes, payloadStart, nextPos);
                    if (!isSoftKaraokeMetadata(metaType, pay) && !isExplicitlyMarkedChord(pay)) {
                        boolean hasVis = hasVisibleText(pay);
                        boolean hasNl = false;
                        for (int k = 0; k < pay.length; k++) {
                            if (isNewline(pay[k])) {
                                hasNl = true;
                                break;
                            }
                        }
                        if (!hasVis) {
                            if (hasNl) {
                                pendingBreak = true;
                                pendingDelta = curDelta;
                                pos = nextPos;
                                continue;
                            }
                            // Preserve space-only lyric events so separate words don't run together
                            writeVlq(out, curDelta);
                            out.write(trackBytes, pos, nextPos - pos);
                            emittedRunningStatus = 0;
                            pendingDelta = 0;
                            pos = nextPos;
                            continue;
                        }
                        boolean startsNl = isNewline(pay[0]);
                        boolean endsNl = isNewline(pay[pay.length - 1]);
                        int firstNonNl = 0;
                        while (firstNonNl < pay.length && isNewline(pay[firstNonNl])) {
                            firstNonNl++;
                        }
                        int lastNonNl = pay.length - 1;
                        while (lastNonNl >= firstNonNl && isNewline(pay[lastNonNl])) {
                            lastNonNl--;
                        }
                        // Split internal newlines into separate FF 01 events so each line starts with '/' or '\'
                        long evDelta = curDelta;
                        boolean breakBeforeSeg = pendingBreak || startsNl;
                        pendingBreak = false;
                        int segStart = firstNonNl;
                        for (int k = firstNonNl; k <= lastNonNl + 1; k++) {
                            boolean atEnd = (k > lastNonNl);
                            boolean atNl = !atEnd && isNewline(pay[k]);
                            if (atNl || atEnd) {
                                if (k > segStart) {
                                    ByteArrayOutputStream np = new ByteArrayOutputStream((k - segStart) + 2);
                                    if (!seenFirstLyric) {
                                        np.write('\\');
                                        seenFirstLyric = true;
                                        lineInParagraph = 1;
                                    } else if (breakBeforeSeg) {
                                        if (lineInParagraph >= 4) {
                                            np.write('\\');
                                            lineInParagraph = 1;
                                        } else {
                                            np.write('/');
                                            lineInParagraph++;
                                        }
                                    }
                                    np.write(pay, segStart, k - segStart);
                                    byte[] outPay = np.toByteArray();
                                    writeVlq(out, evDelta);
                                    out.write(0xFF);
                                    out.write(META_TEXT);
                                    writeVlq(out, outPay.length);
                                    out.write(outPay, 0, outPay.length);
                                    evDelta = 0;
                                    emittedRunningStatus = 0;
                                }
                                if (atNl) {
                                    breakBeforeSeg = true;
                                }
                                segStart = k + 1;
                            }
                        }
                        if (endsNl) {
                            pendingBreak = true;
                        }
                        pendingDelta = 0;
                        pos = nextPos;
                        continue;
                    }
                }
                writeVlq(out, curDelta);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pendingDelta = 0;
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int nextPos = lenRes.nextPos + (int) lenRes.value;
                writeVlq(out, curDelta);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pendingDelta = 0;
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, curDelta);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = b;
                pendingDelta = 0;
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, curDelta);
                if (emittedRunningStatus != runningStatus) {
                    out.write(runningStatus);
                    emittedRunningStatus = runningStatus;
                }
                out.write(trackBytes, pos, nextPos - pos);
                pendingDelta = 0;
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, curDelta);
                out.write(trackBytes, pos, nextPos - pos);
                if (b < 0xF8) {
                    emittedRunningStatus = 0;
                }
                pendingDelta = 0;
                pos = nextPos;
            }
        }
        return out.toByteArray();
    }

    private static class SoltonScanEvent {
        long tick;
        int order;
        byte[] raw;
        boolean isLine;
        byte[] lineText;
        boolean isCc31;
        int cc31Val;
        boolean dropped;
    }

    /**
     * Espande le righe Solton ("<RIGA") usando gli eventi di highlight CC 31 (B0 1F val)
     * in sillabe temporizzate al tick esatto di ciascun highlight, rimuovendo i vecchi CC 31
     * così che l'export verso altri formati mantenga la sincronizzazione sillabica e la
     * riesportazione in Solton non duplichi i CC 31.
     */
    private static byte[] expandSoltonLinesFromTrack(byte[] trackBytes, int targetMetaType) {
        List<SoltonScanEvent> list = new ArrayList<SoltonScanEvent>();
        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        long absTick = 0;
        boolean anyLineWithCc31 = false;
        boolean anyCc31 = false;
        int order = 0;

        while (pos < end) {
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                return trackBytes;
            }
            absTick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                return trackBytes;
            }
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    return trackBytes;
                }
                int metaType = trackBytes[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    return trackBytes;
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                SoltonScanEvent ev = new SoltonScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                if (metaType == targetMetaType && lenRes.value >= 2
                        && trackBytes[payloadStart] == '<'
                        && isWin1252Letter(trackBytes[payloadStart + 1] & 0xFF)) {
                    ev.isLine = true;
                    ev.lineText = Arrays.copyOfRange(trackBytes, payloadStart + 1, nextPos);
                }
                list.add(ev);
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    return trackBytes;
                }
                int nextPos = lenRes.nextPos + (int) lenRes.value;
                SoltonScanEvent ev = new SoltonScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                list.add(ev);
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                SoltonScanEvent ev = new SoltonScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                if (b == 0xB0 && dataBytes == 2 && (trackBytes[pos + 1] & 0xFF) == 0x1F) {
                    ev.isCc31 = true;
                    ev.cc31Val = trackBytes[pos + 2] & 0xFF;
                    anyCc31 = true;
                }
                list.add(ev);
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    return trackBytes;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                byte[] full = new byte[1 + dataBytes];
                full[0] = (byte) runningStatus;
                System.arraycopy(trackBytes, pos, full, 1, dataBytes);
                SoltonScanEvent ev = new SoltonScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = full;
                if (runningStatus == 0xB0 && dataBytes == 2 && (trackBytes[pos] & 0xFF) == 0x1F) {
                    ev.isCc31 = true;
                    ev.cc31Val = trackBytes[pos + 1] & 0xFF;
                    anyCc31 = true;
                }
                list.add(ev);
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    return trackBytes;
                }
                SoltonScanEvent ev = new SoltonScanEvent();
                ev.tick = absTick;
                ev.order = order++;
                ev.raw = Arrays.copyOfRange(trackBytes, pos, nextPos);
                list.add(ev);
                pos = nextPos;
            }
        }

        if (!anyCc31) {
            return trackBytes;
        }

        boolean emittedAnyLine = false;
        for (int i = 0; i < list.size(); i++) {
            SoltonScanEvent ev = list.get(i);
            if (!ev.isLine) {
                continue;
            }
            List<SoltonScanEvent> highlights = new ArrayList<SoltonScanEvent>();
            for (int j = i + 1; j < list.size(); j++) {
                SoltonScanEvent next = list.get(j);
                if (next.isLine) {
                    break;
                }
                if (next.isCc31) {
                    if (next.cc31Val == 0) {
                        next.dropped = true;
                        break;
                    }
                    highlights.add(next);
                }
            }
            if (highlights.isEmpty()) {
                emittedAnyLine = true;
                continue;
            }
            anyLineWithCc31 = true;
            ev.dropped = true;
            byte[] line = ev.lineText;
            int consumed = 0;
            for (int h = 0; h < highlights.size(); h++) {
                SoltonScanEvent hl = highlights.get(h);
                int targetEnd = Math.min(hl.cc31Val, line.length);
                if (h == highlights.size() - 1 && targetEnd < line.length) {
                    targetEnd = line.length;
                }
                if (targetEnd <= consumed) {
                    hl.dropped = true;
                    continue;
                }
                ByteArrayOutputStream np = new ByteArrayOutputStream((targetEnd - consumed) + 1);
                if (emittedAnyLine && consumed == 0) {
                    np.write(CR);
                }
                np.write(line, consumed, targetEnd - consumed);
                byte[] pay = np.toByteArray();
                ByteArrayOutputStream metaRaw = new ByteArrayOutputStream(pay.length + 6);
                metaRaw.write(0xFF);
                metaRaw.write(targetMetaType);
                writeVlq(metaRaw, pay.length);
                metaRaw.write(pay, 0, pay.length);
                hl.raw = metaRaw.toByteArray();
                hl.isCc31 = false;
                consumed = targetEnd;
            }
            emittedAnyLine = true;
        }

        if (!anyLineWithCc31) {
            return trackBytes;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length + 64);
        long prevTick = 0;
        for (SoltonScanEvent ev : list) {
            if (ev.dropped) {
                continue;
            }
            long dt = Math.max(0L, ev.tick - prevTick);
            writeVlq(out, dt);
            out.write(ev.raw, 0, ev.raw.length);
            prevTick = ev.tick;
        }
        return out.toByteArray();
    }

    private static byte[] convertMetaLyricsToSolton(byte[] trackBytes) {
        // Parse into timed events so we can group each lyric line into FF 05 "<LINE" + B0 1F <hilite>
        List<EditTrackEvent> events = new ArrayList<EditTrackEvent>();
        EditTrackEvent eotEvent = null;
        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        long tick = 0;
        int seq = 0;
        int unparsedStart = -1;

        List<Long> lineTicks = new ArrayList<Long>();
        List<Integer> lineCharEnds = new ArrayList<Integer>();
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                unparsedStart = eventStart;
                break;
            }
            tick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                unparsedStart = eventStart;
                break;
            }
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    unparsedStart = eventStart;
                    break;
                }
                int metaType = trackBytes[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                byte[] pay = Arrays.copyOfRange(trackBytes, payloadStart, nextPos);
                if (metaType == 0x2F && eotEvent == null) {
                    eotEvent = new EditTrackEvent();
                    eotEvent.tick = tick;
                    eotEvent.origEventIndex = Integer.MAX_VALUE;
                    eotEvent.isEndOfTrack = true;
                    eotEvent.rawBody = Arrays.copyOfRange(trackBytes, pos, nextPos);
                } else if (metaType == META_LYRIC && !isChordEvent(null, metaType, pay, false)) {
                    // Split payload on 0D/0A into line fragments
                    int segStart = 0;
                    for (int k = 0; k <= pay.length; k++) {
                        boolean isEnd = (k == pay.length);
                        boolean isNl = !isEnd && isNewline(pay[k]);
                        if (isNl || isEnd) {
                            if (k > segStart) {
                                lineBuf.write(pay, segStart, k - segStart);
                                lineTicks.add(Long.valueOf(tick));
                                lineCharEnds.add(Integer.valueOf(lineBuf.size()));
                            }
                            if (isNl && lineBuf.size() > 0) {
                                seq = flushSoltonLine(events, lineBuf, lineTicks, lineCharEnds, seq);
                            }
                            segStart = k + 1;
                        }
                    }
                } else if ((metaType == META_TEXT || metaType == META_LYRIC)
                        && isChordEvent(null, metaType, pay, false)) {
                    String cleanChord = formatChordForOutput(new String(pay, MIDI_TEXT_CHARSET), OutputLyricFormat.SOLTON);
                    if (!cleanChord.isEmpty()) {
                        EditTrackEvent cev = new EditTrackEvent();
                        cev.tick = tick;
                        cev.origEventIndex = seq++;
                        cev.isMetaEdit = true;
                        cev.metaType = META_LYRIC;
                        cev.payload = cleanChord.getBytes(MIDI_TEXT_CHARSET);
                        events.add(cev);
                    }
                } else {
                    EditTrackEvent ev = new EditTrackEvent();
                    ev.tick = tick;
                    ev.origEventIndex = seq++;
                    ev.rawBody = Arrays.copyOfRange(trackBytes, pos, nextPos);
                    events.add(ev);
                }
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                if (b == 0xF0 && isWordBoxChordSysEx(trackBytes, payloadStart, payloadLen)) {
                    String cleanChord = formatChordForOutput(new String(
                            extractWordBoxTextBytes(trackBytes, payloadStart, payloadLen), MIDI_TEXT_CHARSET),
                            OutputLyricFormat.SOLTON);
                    if (!cleanChord.isEmpty()) {
                        EditTrackEvent cev = new EditTrackEvent();
                        cev.tick = tick;
                        cev.origEventIndex = seq++;
                        cev.isMetaEdit = true;
                        cev.metaType = META_LYRIC;
                        cev.payload = cleanChord.getBytes(MIDI_TEXT_CHARSET);
                        events.add(cev);
                    }
                } else {
                    EditTrackEvent ev = new EditTrackEvent();
                    ev.tick = tick;
                    ev.origEventIndex = seq++;
                    ev.rawBody = Arrays.copyOfRange(trackBytes, pos, nextPos);
                    events.add(ev);
                }
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                EditTrackEvent ev = new EditTrackEvent();
                ev.tick = tick;
                ev.origEventIndex = seq++;
                ev.rawBody = Arrays.copyOfRange(trackBytes, pos, nextPos);
                events.add(ev);
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    unparsedStart = eventStart;
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                EditTrackEvent ev = new EditTrackEvent();
                ev.tick = tick;
                ev.origEventIndex = seq++;
                ev.impliedStatus = runningStatus;
                ev.rawBody = Arrays.copyOfRange(trackBytes, pos, nextPos);
                events.add(ev);
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                EditTrackEvent ev = new EditTrackEvent();
                ev.tick = tick;
                ev.origEventIndex = seq++;
                ev.rawBody = Arrays.copyOfRange(trackBytes, pos, nextPos);
                events.add(ev);
                pos = nextPos;
            }
        }
        if (lineBuf.size() > 0) {
            seq = flushSoltonLine(events, lineBuf, lineTicks, lineCharEnds, seq);
        }

        Collections.sort(events, new Comparator<EditTrackEvent>() {
            @Override
            public int compare(EditTrackEvent a, EditTrackEvent b) {
                if (a.tick != b.tick) {
                    return a.tick < b.tick ? -1 : 1;
                }
                return Integer.compare(a.origEventIndex, b.origEventIndex);
            }
        });
        if (eotEvent != null) {
            long maxTick = events.isEmpty() ? 0L : events.get(events.size() - 1).tick;
            if (maxTick > eotEvent.tick) {
                eotEvent.tick = maxTick;
            }
            events.add(eotEvent);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length + 64);
        long prevTick = 0;
        int emittedRunningStatus = 0;
        for (int i = 0; i < events.size(); i++) {
            EditTrackEvent ev = events.get(i);
            long dt = Math.max(0L, ev.tick - prevTick);
            prevTick = ev.tick;
            writeVlq(out, dt);
            if (ev.isMetaEdit) {
                out.write(0xFF);
                out.write(ev.metaType);
                writeVlq(out, ev.payload.length);
                out.write(ev.payload, 0, ev.payload.length);
                emittedRunningStatus = 0;
            } else {
                if (ev.impliedStatus != 0 && emittedRunningStatus != ev.impliedStatus) {
                    out.write(ev.impliedStatus);
                    emittedRunningStatus = ev.impliedStatus;
                } else if (ev.rawBody.length > 0) {
                    int b0 = ev.rawBody[0] & 0xFF;
                    if (b0 >= 0x80 && b0 <= 0xEF) {
                        emittedRunningStatus = b0;
                    } else if (b0 == 0xF0 || b0 == 0xF7 || (b0 >= 0xF1 && b0 <= 0xF6) || b0 == 0xFF) {
                        emittedRunningStatus = 0;
                    }
                }
                out.write(ev.rawBody, 0, ev.rawBody.length);
            }
        }
        if (unparsedStart >= 0 && unparsedStart < end) {
            out.write(trackBytes, unparsedStart, end - unparsedStart);
        }
        return out.toByteArray();
    }

    private static int flushSoltonLine(List<EditTrackEvent> events,
                                       ByteArrayOutputStream lineBuf,
                                       List<Long> lineTicks,
                                       List<Integer> lineCharEnds,
                                       int seq) {
        byte[] raw = lineBuf.toByteArray();
        if (raw.length > 0 && !lineTicks.isEmpty()) {
            long firstTick = lineTicks.get(0).longValue();
            byte[] withPrefix = new byte[raw.length + 1];
            withPrefix[0] = '<';
            System.arraycopy(raw, 0, withPrefix, 1, raw.length);
            EditTrackEvent lineEv = new EditTrackEvent();
            lineEv.tick = firstTick;
            lineEv.origEventIndex = seq++;
            lineEv.isMetaEdit = true;
            lineEv.metaType = META_LYRIC;
            lineEv.payload = withPrefix;
            events.add(lineEv);

            for (int i = 0; i < lineTicks.size(); i++) {
                int count = Math.min(127, Math.max(1, lineCharEnds.get(i).intValue()));
                EditTrackEvent cc = new EditTrackEvent();
                cc.tick = lineTicks.get(i).longValue();
                cc.origEventIndex = seq++;
                cc.rawBody = new byte[]{(byte) 0xB0, (byte) 0x1F, (byte) count};
                events.add(cc);
            }
        }
        lineBuf.reset();
        lineTicks.clear();
        lineCharEnds.clear();
        return seq;
    }

    private static String toGeneralmusicWxAscii(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\u00e0': sb.append("a'"); break;
                case '\u00e8': case '\u00e9': sb.append("e'"); break;
                case '\u00ec': sb.append("i'"); break;
                case '\u00f2': sb.append("o'"); break;
                case '\u00f9': sb.append("u'"); break;
                case '\u00c0': sb.append("A'"); break;
                case '\u00c8': case '\u00c9': sb.append("E'"); break;
                case '\u00cc': sb.append("I'"); break;
                case '\u00d2': sb.append("O'"); break;
                case '\u00d9': sb.append("U'"); break;
                default: sb.append(c); break;
            }
        }
        return sb.toString();
    }

    /**
     * Converte una stringa accordo nel formato canonico del formato di output richiesto.
     * Esempi:
     * - GEM WX -> WORDBOX: "C min7" -> "Cm7", "F# min / C#" -> "F#m/C#", "G 7" -> "G7"
     * - WORDBOX -> GEM WX: "Cm7" -> "C min7", "F#m/C#" -> "F# min/C#", "G7" -> "G 7"
     * - Tune1000 / Solton: "C min7" -> "%Cm7"
     */
    public static String formatChordForOutput(String rawChord, OutputLyricFormat targetFormat) {
        String clean = stripChordWrappers(rawChord);
        if (clean.isEmpty()) {
            return "";
        }
        OutputLyricFormat fmt = (targetFormat != null) ? targetFormat : OutputLyricFormat.KEEP;
        if (fmt == OutputLyricFormat.KEEP) {
            return clean;
        }
        boolean wxStyle = (fmt == OutputLyricFormat.GENERALMUSIC_WX);
        boolean percentPrefix = (fmt == OutputLyricFormat.TUNE1000 || fmt == OutputLyricFormat.SOLTON);
        boolean preserveBrackets = !wxStyle && !percentPrefix && fmt != OutputLyricFormat.WORDBOX
                && rawChord != null && rawChord.trim().startsWith("[") && rawChord.trim().endsWith("]");

        // Preserve multiple chords separated by '|' or ','
        if (clean.indexOf('|') >= 0 || clean.indexOf(',') >= 0) {
            StringBuilder sb = new StringBuilder();
            int start = 0;
            for (int i = 0; i <= clean.length(); i++) {
                char ch = (i < clean.length()) ? clean.charAt(i) : '\0';
                if (i == clean.length() || ch == '|' || ch == ',') {
                    String part = clean.substring(start, i).trim();
                    if (!part.isEmpty()) {
                        sb.append(formatChordPhrase(part, wxStyle));
                    }
                    if (i < clean.length()) {
                        sb.append(ch == '|' ? " | " : ", ");
                    }
                    start = i + 1;
                }
            }
            String out = sb.toString().trim();
            if (percentPrefix && !out.isEmpty()) {
                return "%" + out;
            }
            return (preserveBrackets && !out.isEmpty()) ? ("[" + out + "]") : out;
        }

        String formatted = formatChordPhrase(clean, wxStyle);
        if (percentPrefix && !formatted.isEmpty()) {
            return "%" + formatted;
        }
        return (preserveBrackets && !formatted.isEmpty()) ? ("[" + formatted + "]") : formatted;
    }

    private static List<String> groupChordTokens(String segment) {
        List<String> grouped = new ArrayList<String>();
        if (segment == null) {
            return grouped;
        }
        String trimmed = segment.trim();
        if (trimmed.isEmpty()) {
            return grouped;
        }
        String[] rawTokens = trimmed.split("\\s+");
        for (int i = 0; i < rawTokens.length; i++) {
            String tok = rawTokens[i];
            if (tok.isEmpty()) {
                continue;
            }
            if (tok.equals("/") && !grouped.isEmpty() && i + 1 < rawTokens.length) {
                boolean nextStartsMultiTokenChord = (i + 2 < rawTokens.length)
                        && !isSingleChordToken(rawTokens[i + 2])
                        && isSingleChordToken(rawTokens[i + 1] + " " + rawTokens[i + 2]);
                if (!nextStartsMultiTokenChord) {
                    String mergedSlash = grouped.get(grouped.size() - 1) + " / " + rawTokens[i + 1];
                    if (isSingleChordToken(mergedSlash)) {
                        grouped.set(grouped.size() - 1, mergedSlash);
                        i++;
                        continue;
                    }
                }
            }
            if (!grouped.isEmpty()) {
                String merged = grouped.get(grouped.size() - 1) + " " + tok;
                if (isSingleChordToken(merged)) {
                    grouped.set(grouped.size() - 1, merged);
                    continue;
                }
            }
            grouped.add(tok);
        }
        return grouped;
    }

    private static String formatChordPhrase(String phrase, boolean wxStyle) {
        if (phrase == null || phrase.isEmpty()) {
            return "";
        }
        if (isSingleChordToken(phrase)) {
            return formatSingleChordSymbol(phrase, wxStyle);
        }
        List<String> grouped = groupChordTokens(phrase);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < grouped.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(formatSingleChordSymbol(grouped.get(i), wxStyle));
        }
        return sb.toString();
    }

    private static String parseChordNoteName(String s, int[] outEnd) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        // Try Italian note names first (case-insensitive)
        String low = s.toLowerCase(Locale.ROOT);
        String[][] itMap = {
            {"sol", "G"}, {"do", "C"}, {"re", "D"}, {"mi", "E"}, {"fa", "F"}, {"la", "A"}, {"si", "B"}
        };
        for (int i = 0; i < itMap.length; i++) {
            String it = itMap[i][0];
            if (low.startsWith(it)) {
                int end = it.length();
                // Avoid matching English "A" or "D" followed by unrelated letters
                if (end < s.length() && Character.isLetter(s.charAt(end))) {
                    char nextC = s.charAt(end);
                    String restLow = low.substring(end);
                    if (nextC != 'b' && nextC != 'm' && nextC != 'M'
                            && !restLow.startsWith("min") && !restLow.startsWith("maj")
                            && !restLow.startsWith("dim") && !restLow.startsWith("aug")
                            && !restLow.startsWith("sus") && !restLow.startsWith("add")) {
                        continue;
                    }
                }
                String acc = "";
                if (end < s.length()) {
                    char a = s.charAt(end);
                    if (a == '#' || a == '\u266f') {
                        acc = "#";
                        end++;
                    } else if (a == 'b' || a == '\u266d') {
                        acc = "b";
                        end++;
                    }
                }
                outEnd[0] = end;
                return itMap[i][1] + acc;
            }
        }
        // English note A..G
        char c0 = s.charAt(0);
        if (c0 >= 'A' && c0 <= 'G') {
            int end = 1;
            String acc = "";
            if (end < s.length()) {
                char a = s.charAt(end);
                if (a == '#' || a == '\u266f') {
                    acc = "#";
                    end++;
                } else if (a == 'b' || a == '\u266d') {
                    acc = "b";
                    end++;
                }
            }
            outEnd[0] = end;
            return c0 + acc;
        }
        return null;
    }

    private static String formatSingleChordSymbol(String raw, boolean wxStyle) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        if (s.equalsIgnoreCase("N.C.") || s.equalsIgnoreCase("NC")
                || s.equalsIgnoreCase("NoChords") || s.equalsIgnoreCase("NoChord")) {
            return s;
        }

        // Split optional slash bass at the end (e.g. "C min7 / G" -> main="C min7", bass="G")
        // Do not split "6/9" (digits after '/')
        String mainPart = s;
        String bass = "";
        int slashIdx = s.lastIndexOf('/');
        if (slashIdx > 0 && slashIdx < s.length() - 1) {
            String candidateBass = s.substring(slashIdx + 1).trim();
            int[] bassEnd = new int[1];
            String parsedBass = parseChordNoteName(candidateBass, bassEnd);
            if (parsedBass != null && bassEnd[0] == candidateBass.length()) {
                mainPart = s.substring(0, slashIdx).trim();
                bass = "/" + parsedBass;
            }
        }

        int[] rootEnd = new int[1];
        String root = parseChordNoteName(mainPart, rootEnd);
        if (root == null) {
            return s;
        }
        String qualRaw = mainPart.substring(rootEnd[0]).trim();
        if (qualRaw.isEmpty()) {
            return root + bass;
        }

        // Collapse spaces inside quality/extensions
        String qCompact = qualRaw.replaceAll("\\s+", "");
        String qLow = qCompact.toLowerCase(Locale.ROOT);

        // Bare major triad ("maj", "M") -> empty quality
        if (qCompact.equals("M") || qLow.equals("maj")) {
            return root + bass;
        }

        // Normalize common extension spellings
        String body;
        if (qCompact.equals("\u00f8") || qCompact.equals("\u00f87")) {
            body = wxStyle ? "min7b5" : "m7b5";
        } else if (qLow.startsWith("min")) {
            String ext = normalizeChordExtensions(qCompact.substring(3));
            body = (wxStyle ? "min" : "m") + ext;
        } else if (qCompact.startsWith("m") && !qLow.startsWith("maj")) {
            String ext = normalizeChordExtensions(qCompact.substring(1));
            body = (wxStyle ? "min" : "m") + ext;
        } else if (qCompact.startsWith("-")) {
            String ext = normalizeChordExtensions(qCompact.substring(1));
            body = (wxStyle ? "min" : "m") + ext;
        } else if (qLow.startsWith("maj")) {
            String ext = normalizeChordExtensions(qCompact.substring(3));
            body = "maj" + ext;
        } else if (qCompact.startsWith("M") && qCompact.length() >= 2 && Character.isDigit(qCompact.charAt(1))) {
            String ext = normalizeChordExtensions(qCompact.substring(1));
            body = "maj" + ext;
        } else if (qCompact.startsWith("\u0394")) {
            String ext = normalizeChordExtensions(qCompact.substring(1));
            body = "maj" + (ext.isEmpty() ? "7" : ext);
        } else if (qLow.startsWith("dim")) {
            String ext = normalizeChordExtensions(qCompact.substring(3));
            body = "dim" + ext;
        } else if (qCompact.startsWith("\u00b0")) {
            String ext = normalizeChordExtensions(qCompact.substring(1));
            body = "dim" + ext;
        } else if (qLow.startsWith("aug")) {
            String ext = normalizeChordExtensions(qCompact.substring(3));
            body = "aug" + ext;
        } else if (qCompact.startsWith("+")) {
            String ext = normalizeChordExtensions(qCompact.substring(1));
            body = "aug" + ext;
        } else {
            body = normalizeChordExtensions(qCompact);
        }

        if (body.isEmpty()) {
            return root + bass;
        }
        return wxStyle ? (root + " " + body + bass) : (root + body + bass);
    }

    private static String normalizeChordExtensions(String ext) {
        if (ext == null || ext.isEmpty()) {
            return "";
        }
        if (ext.equals("1+5") || ext.equals("1+8") || ext.equals("1+2+5")) {
            return ext;
        }
        String r = ext.replace('\u266f', '#').replace('\u266d', 'b');
        // Normalize "(maj7)" / "maj7" after minor to "Maj7" when preceded by nothing else, or keep standard casing
        if (r.equalsIgnoreCase("(maj7)") || r.equalsIgnoreCase("maj7") || r.equals("M7")) {
            return "Maj7";
        }
        // Normalize "-5" -> "b5", "+5" -> "#5" in extensions (e.g. m7-5 -> m7b5)
        r = r.replace("-5", "b5").replace("-9", "b9").replace("+5", "#5").replace("+9", "#9");
        return r;
    }

    private static String formatGeneralmusicWxChord(String chord) {
        return formatChordForOutput(chord, OutputLyricFormat.GENERALMUSIC_WX);
    }

    private static boolean isWordJoinByte(byte b) {
        int v = b & 0xFF;
        return isWin1252AlphaNum(v) || v == '\'';
    }

    /**
     * In input Generalmusic WX: rimuove '_' di sillabazione a fine sillaba (es. "stru_men_to")
     * e converte il marcatore fine paragrafo '¶' (0xB6) in 0D.
     */
    private static byte[] stripGeneralmusicWxInputMarkers(byte[] trackBytes, int targetMetaType) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length);
        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        int emittedRunningStatus = 0;
        boolean anyChanged = false;

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                out.write(trackBytes, eventStart, end - eventStart);
                return anyChanged ? out.toByteArray() : trackBytes;
            }
            pos = delta.nextPos;
            if (pos >= end) {
                out.write(trackBytes, eventStart, end - eventStart);
                return anyChanged ? out.toByteArray() : trackBytes;
            }
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return anyChanged ? out.toByteArray() : trackBytes;
                }
                int metaType = trackBytes[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return anyChanged ? out.toByteArray() : trackBytes;
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                if (metaType == targetMetaType && lenRes.value > 0) {
                    byte[] pay = Arrays.copyOfRange(trackBytes, payloadStart, nextPos);
                    ByteArrayOutputStream np = new ByteArrayOutputStream(pay.length);
                    boolean changed = false;
                    for (int k = 0; k < pay.length; k++) {
                        int v = pay[k] & 0xFF;
                        if (v == 0xB6) { // '¶' fine paragrafo WX
                            np.write(CR);
                            changed = true;
                        } else if (v == '_' && (k == pay.length - 1 || isNewline(pay[k + 1]) || isWordJoinByte(pay[k + 1]))) {
                            if (k > 0 && isWordJoinByte(pay[k - 1])) {
                                changed = true;
                                continue;
                            }
                            np.write(v);
                        } else {
                            np.write(v);
                        }
                    }
                    if (changed) {
                        anyChanged = true;
                        byte[] outPay = np.toByteArray();
                        writeVlq(out, delta.value);
                        out.write(0xFF);
                        out.write(metaType);
                        writeVlq(out, outPay.length);
                        out.write(outPay, 0, outPay.length);
                        emittedRunningStatus = 0;
                        pos = nextPos;
                        continue;
                    }
                }
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return anyChanged ? out.toByteArray() : trackBytes;
                }
                int nextPos = lenRes.nextPos + (int) lenRes.value;
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return anyChanged ? out.toByteArray() : trackBytes;
                }
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = b;
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return anyChanged ? out.toByteArray() : trackBytes;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return anyChanged ? out.toByteArray() : trackBytes;
                }
                writeVlq(out, delta.value);
                if (emittedRunningStatus != runningStatus) {
                    out.write(runningStatus);
                    emittedRunningStatus = runningStatus;
                }
                out.write(trackBytes, pos, nextPos - pos);
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return anyChanged ? out.toByteArray() : trackBytes;
                }
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                if (b < 0xF8) {
                    emittedRunningStatus = 0;
                }
                pos = nextPos;
            }
        }
        return anyChanged ? out.toByteArray() : trackBytes;
    }

    /**
     * Formatta l'output per Generalmusic WX (manuale WX2/WX400):
     * - Lyrics FF 05: aggiunge '_' tra sillabe consecutive della stessa parola (es. "stru_" + "men_" + "to ")
     *   e converte le vocali accentate in ASCII con apostrofo (a', e', ...).
     * - Chords FF 01: notazione internazionale pulita con spazio tra nota e tipo (es. "C m7").
     */
    private static byte[] convertMetaLyricsToGeneralmusicWx(byte[] trackBytes) {
        // Prima normalizza gli accordi nel formato Generalmusic WX (es. "Cm7" -> "C min7", convertendo anche WORDBOX SysEx)
        byte[] base = normalizeChordsForFormat(trackBytes, OutputLyricFormat.GENERALMUSIC_WX);

        // Pass 1: raccogli i payload FF 05 nell'ordine della traccia per sapere se la sillaba successiva continua la parola
        List<byte[]> lyricPayloads = new ArrayList<byte[]>();
        {
            int p = 0;
            int e = base.length;
            int rs = 0;
            while (p < e) {
                VlqResult d = readVlq(base, p, e);
                if (!d.ok) break;
                p = d.nextPos;
                if (p >= e) break;
                int b = base[p] & 0xFF;
                if (b == 0xFF) {
                    if (p + 2 >= e) break;
                    int mt = base[p + 1] & 0xFF;
                    VlqResult lr = readVlq(base, p + 2, e);
                    if (!lr.ok || lr.value < 0 || lr.nextPos + lr.value > e) break;
                    int ps = lr.nextPos;
                    int np = ps + (int) lr.value;
                    if (mt == META_LYRIC) {
                        lyricPayloads.add(Arrays.copyOfRange(base, ps, np));
                    }
                    p = np;
                } else if (b == 0xF0 || b == 0xF7) {
                    rs = 0;
                    VlqResult lr = readVlq(base, p + 1, e);
                    if (!lr.ok || lr.value < 0 || lr.nextPos + lr.value > e) break;
                    p = lr.nextPos + (int) lr.value;
                } else if (b >= 0x80 && b <= 0xEF) {
                    rs = b;
                    p += 1 + ((b >= 0xC0 && b <= 0xDF) ? 1 : 2);
                } else if (b < 0x80) {
                    if (rs < 0x80 || rs > 0xEF) break;
                    p += (rs >= 0xC0 && rs <= 0xDF) ? 1 : 2;
                } else {
                    if (b < 0xF8) rs = 0;
                    p += 1 + ((b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0));
                }
            }
        }

        // Pass 2: riscrivi FF 05 (aggiungendo '_' dove serve + accenti ASCII) e FF 01 accordi (spazio tra nota e tipo)
        ByteArrayOutputStream out = new ByteArrayOutputStream(base.length + lyricPayloads.size() * 2);
        int pos = 0;
        int end = base.length;
        int runningStatus = 0;
        int emittedRunningStatus = 0;
        int lyricIdx = 0;

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(base, pos, end);
            if (!delta.ok) {
                out.write(base, eventStart, end - eventStart);
                return out.toByteArray();
            }
            pos = delta.nextPos;
            if (pos >= end) {
                out.write(base, eventStart, end - eventStart);
                return out.toByteArray();
            }
            int b = base[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    out.write(base, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int metaType = base[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(base, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(base, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                if (metaType == META_LYRIC) {
                    byte[] pay = Arrays.copyOfRange(base, payloadStart, nextPos);
                    String asciiText = toGeneralmusicWxAscii(new String(pay, MIDI_TEXT_CHARSET));
                    byte[] asciiBytes = asciiText.getBytes(MIDI_TEXT_CHARSET);
                    boolean appendUnderscore = false;
                    if (asciiBytes.length > 0 && isWordJoinByte(asciiBytes[asciiBytes.length - 1])) {
                        // Guarda la prossima sillaba visibile
                        for (int nxt = lyricIdx + 1; nxt < lyricPayloads.size(); nxt++) {
                            byte[] nextPay = lyricPayloads.get(nxt);
                            if (nextPay.length == 0) {
                                continue;
                            }
                            if (isWordJoinByte(nextPay[0])) {
                                appendUnderscore = true;
                            }
                            break;
                        }
                    }
                    lyricIdx++;
                    byte[] outPay = appendUnderscore ? Arrays.copyOf(asciiBytes, asciiBytes.length + 1) : asciiBytes;
                    if (appendUnderscore) {
                        outPay[outPay.length - 1] = '_';
                    }
                    writeVlq(out, delta.value);
                    out.write(0xFF);
                    out.write(META_LYRIC);
                    writeVlq(out, outPay.length);
                    out.write(outPay, 0, outPay.length);
                    emittedRunningStatus = 0;
                    pos = nextPos;
                    continue;
                } else if (metaType == META_TEXT) {
                    byte[] pay = Arrays.copyOfRange(base, payloadStart, nextPos);
                    if (isChordEvent(null, metaType, pay, true)) {
                        String raw = new String(pay, MIDI_TEXT_CHARSET)
                                .replace("\r", "").replace("\n", "").replace("\0", "").trim();
                        String formatted = formatGeneralmusicWxChord(raw);
                        byte[] outPay = formatted.getBytes(MIDI_TEXT_CHARSET);
                        writeVlq(out, delta.value);
                        out.write(0xFF);
                        out.write(META_TEXT);
                        writeVlq(out, outPay.length);
                        out.write(outPay, 0, outPay.length);
                        emittedRunningStatus = 0;
                        pos = nextPos;
                        continue;
                    }
                }
                writeVlq(out, delta.value);
                out.write(base, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(base, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(base, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int nextPos = lenRes.nextPos + (int) lenRes.value;
                writeVlq(out, delta.value);
                out.write(base, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(base, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, delta.value);
                out.write(base, pos, nextPos - pos);
                emittedRunningStatus = b;
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    out.write(base, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    out.write(base, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, delta.value);
                if (emittedRunningStatus != runningStatus) {
                    out.write(runningStatus);
                    emittedRunningStatus = runningStatus;
                }
                out.write(base, pos, nextPos - pos);
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(base, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, delta.value);
                out.write(base, pos, nextPos - pos);
                if (b < 0xF8) {
                    emittedRunningStatus = 0;
                }
                pos = nextPos;
            }
        }
        return out.toByteArray();
    }

    private static byte[] normalizeChordsForFormat(byte[] trackBytes, OutputLyricFormat targetFormat) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(trackBytes.length + 32);
        int pos = 0;
        int end = trackBytes.length;
        int runningStatus = 0;
        int emittedRunningStatus = 0;
        String trackName = null;
        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(trackBytes, pos, end);
            if (!delta.ok) {
                out.write(trackBytes, eventStart, end - eventStart);
                return out.toByteArray();
            }
            pos = delta.nextPos;
            if (pos >= end) {
                out.write(trackBytes, eventStart, end - eventStart);
                return out.toByteArray();
            }
            int b = trackBytes[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int metaType = trackBytes[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(trackBytes, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                if (metaType == 0x03 && trackName == null) {
                    trackName = new String(trackBytes, payloadStart, (int) lenRes.value, MIDI_TEXT_CHARSET);
                }
                if (metaType == META_TEXT || metaType == META_LYRIC) {
                    byte[] pay = Arrays.copyOfRange(trackBytes, payloadStart, nextPos);
                    boolean textLyricsFormat = isTextOutputFormat(targetFormat);
                    boolean isChordTrack = trackName != null
                            && (trackName.toLowerCase(Locale.ROOT).contains("chord")
                                || trackName.toLowerCase(Locale.ROOT).contains("accord"));
                    boolean skipMeta = isSoftKaraokeMetadata(metaType, pay);
                    if (!skipMeta && isChordEvent(null, metaType, pay, metaType == META_TEXT && (!textLyricsFormat || isChordTrack))) {
                        String formatted = formatChordForOutput(new String(pay, MIDI_TEXT_CHARSET), targetFormat);
                        if (!formatted.isEmpty()) {
                            byte[] np = formatted.getBytes(MIDI_TEXT_CHARSET);
                            writeVlq(out, delta.value);
                            if (targetFormat == OutputLyricFormat.WORDBOX) {
                                writeWordBoxChordSysEx(out, np);
                            } else {
                                out.write(0xFF);
                                out.write(META_TEXT);
                                writeVlq(out, np.length);
                                out.write(np, 0, np.length);
                            }
                            emittedRunningStatus = 0;
                            pos = nextPos;
                            continue;
                        }
                    }
                }
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(trackBytes, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                if (b == 0xF0 && isWordBoxChordSysEx(trackBytes, payloadStart, payloadLen)) {
                    String formatted = formatChordForOutput(new String(
                            extractWordBoxTextBytes(trackBytes, payloadStart, payloadLen), MIDI_TEXT_CHARSET),
                            targetFormat);
                    if (!formatted.isEmpty()) {
                        byte[] np = formatted.getBytes(MIDI_TEXT_CHARSET);
                        writeVlq(out, delta.value);
                        if (targetFormat == OutputLyricFormat.WORDBOX) {
                            writeWordBoxChordSysEx(out, np);
                        } else {
                            out.write(0xFF);
                            out.write(META_TEXT);
                            writeVlq(out, np.length);
                            out.write(np, 0, np.length);
                        }
                        emittedRunningStatus = 0;
                        pos = nextPos;
                        continue;
                    }
                }
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = 0;
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                emittedRunningStatus = b;
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, delta.value);
                if (emittedRunningStatus != runningStatus) {
                    out.write(runningStatus);
                    emittedRunningStatus = runningStatus;
                }
                out.write(trackBytes, pos, nextPos - pos);
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(trackBytes, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                writeVlq(out, delta.value);
                out.write(trackBytes, pos, nextPos - pos);
                if (b < 0xF8) {
                    emittedRunningStatus = 0;
                }
                pos = nextPos;
            }
        }
        return out.toByteArray();
    }

    private static TrackResult fixTrack(byte[] data, int start, int end, Options options, int division) {
        TrackSourceInfo srcInfo = detectTrackSources(data, start, end);
        InputLyricSource resolvedIn = resolveInputSource(options, srcInfo);
        OutputLyricFormat resolvedOut = resolveOutputFormat(options, resolvedIn);

        if (resolvedIn == null) {
            // Even on chord-only tracks (no lyrics), convert chord strings when an explicit output format is requested
            if (options != null && options.outputFormat != null && options.outputFormat != OutputLyricFormat.KEEP) {
                byte[] origSlice = Arrays.copyOfRange(data, start, end);
                byte[] converted = normalizeChordsForFormat(origSlice, options.outputFormat);
                if (!Arrays.equals(origSlice, converted)) {
                    TrackResult cr = new TrackResult();
                    cr.modified = true;
                    cr.newTrackBytes = converted;
                    cr.textFixes = 1;
                    return cr;
                }
            }
            return new TrackResult();
        }

        InputLyricSource baseIn = baseInputChannel(resolvedIn);
        boolean hasOtherSources = (baseIn != InputLyricSource.WORDBOX && srcInfo.hasAnyWordBox)
                || (baseIn != InputLyricSource.LYRIC && srcInfo.hasLyric)
                || (baseIn != InputLyricSource.TEXT && srcInfo.hasText);
        boolean specialOutput = (resolvedOut == OutputLyricFormat.WORDBOX
                || resolvedOut == OutputLyricFormat.SOFT_KARAOKE
                || resolvedOut == OutputLyricFormat.SOLTON
                || resolvedOut == OutputLyricFormat.TUNE1000
                || resolvedOut == OutputLyricFormat.GENERALMUSIC_WX
                || resolvedOut == OutputLyricFormat.YAMAHA_XF);
        boolean explicitOutput = (options != null && options.outputFormat != null
                && options.outputFormat != OutputLyricFormat.KEEP);
        boolean formatChanges = specialOutput
                || explicitOutput
                || (baseIn == InputLyricSource.WORDBOX && resolvedOut != OutputLyricFormat.WORDBOX)
                || (baseIn == InputLyricSource.LYRIC && resolvedOut != OutputLyricFormat.LYRIC)
                || (baseIn == InputLyricSource.TEXT && resolvedOut != OutputLyricFormat.TEXT);

        if (baseIn == InputLyricSource.WORDBOX || hasOtherSources || formatChanges
                || resolvedIn == InputLyricSource.SOLTON || srcInfo.hasSolton
                || resolvedIn == InputLyricSource.GENERALMUSIC_WX) {
            int targetMetaType = isTextOutputFormat(resolvedOut) ? META_TEXT : META_LYRIC;
            byte[] normalized = normalizeTrackSourcesForFix(data, start, end, resolvedIn, resolvedOut, targetMetaType);
            if (baseIn == InputLyricSource.WORDBOX) {
                normalized = expandWordBoxLinesFromTrack(normalized, targetMetaType, resolvedOut == OutputLyricFormat.WORDBOX);
            }
            if (resolvedIn == InputLyricSource.SOLTON || srcInfo.hasSolton) {
                normalized = expandSoltonLinesFromTrack(normalized, targetMetaType);
            }
            if (resolvedIn == InputLyricSource.GENERALMUSIC_WX) {
                normalized = stripGeneralmusicWxInputMarkers(normalized, targetMetaType);
            }
            Options eff = options.copy();
            eff.fixLyric = (targetMetaType == META_LYRIC);
            eff.fixText = (targetMetaType == META_TEXT);
            TrackResult inner = fixTrackCore(normalized, 0, normalized.length, eff, division);
            byte[] afterFix = inner.modified ? inner.newTrackBytes : normalized;
            if (resolvedOut == OutputLyricFormat.WORDBOX) {
                afterFix = convertMetaLyricsToWordBox(afterFix, targetMetaType);
            } else if (resolvedOut == OutputLyricFormat.SOFT_KARAOKE) {
                afterFix = normalizeChordsForFormat(convertMetaLyricsToSoftKaraoke(afterFix), OutputLyricFormat.SOFT_KARAOKE);
            } else if (resolvedOut == OutputLyricFormat.SOLTON) {
                afterFix = convertMetaLyricsToSolton(afterFix);
            } else if (resolvedOut == OutputLyricFormat.TUNE1000) {
                afterFix = normalizeChordsForFormat(afterFix, OutputLyricFormat.TUNE1000);
            } else if (resolvedOut == OutputLyricFormat.GENERALMUSIC_WX) {
                afterFix = convertMetaLyricsToGeneralmusicWx(afterFix);
            } else if (options != null && options.outputFormat != null && options.outputFormat != OutputLyricFormat.KEEP) {
                afterFix = normalizeChordsForFormat(afterFix, resolvedOut);
            }
            byte[] origSlice = Arrays.copyOfRange(data, start, end);
            if (!Arrays.equals(origSlice, afterFix)) {
                inner.modified = true;
                inner.newTrackBytes = afterFix;
                if (inner.lyricFixes == 0 && inner.textFixes == 0 && inner.crossEventFixes == 0) {
                    if (isTextOutputFormat(resolvedOut)) {
                        inner.textFixes = 1;
                    } else {
                        inner.lyricFixes = 1;
                    }
                }
            } else {
                inner.modified = false;
                inner.newTrackBytes = null;
            }
            return inner;
        }

        Options eff = options.copy();
        eff.fixLyric = (baseIn == InputLyricSource.LYRIC);
        eff.fixText = (baseIn == InputLyricSource.TEXT);
        return fixTrackCore(data, start, end, eff, division);
    }

    private static TrackResult fixTrackCore(byte[] data, int start, int end, Options options, int division) {
        TrackResult tr = new TrackResult();
        List<TrackEvent> events = new ArrayList<TrackEvent>();

        int pos = start;
        int runningStatus = 0;
        int unparsedStart = -1;
        String trackName = null;

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                unparsedStart = eventStart;
                break;
            }
            pos = delta.nextPos;
            if (pos >= end) {
                unparsedStart = eventStart;
                break;
            }

            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                // Meta event
                if (pos + 2 >= end) {
                    unparsedStart = eventStart;
                    break;
                }
                int metaType = data[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;

                TrackEvent ev = new TrackEvent();
                ev.deltaTime = delta.value;
                ev.metaType = metaType;
                ev.hasNonEmptyMetaPayload = payloadLen > 0;
                if (metaType == 0x03 && trackName == null && payloadLen > 0) {
                    trackName = new String(data, payloadStart, payloadLen, MIDI_TEXT_CHARSET);
                }
                if (payloadLen > 0 && (metaType == META_LYRIC || metaType == META_TEXT)) {
                    byte[] metaSlice = Arrays.copyOfRange(data, payloadStart, nextPos);
                    if (!isSoftKaraokeMetadata(metaType, metaSlice)) {
                        for (int k = 0; k < metaSlice.length; k++) {
                            if (!isNewline(metaSlice[k]) && !isBlankSeparator(metaSlice[k])) {
                                ev.hasNonNewlineMetaPayload = true;
                                break;
                            }
                        }
                    }
                }
                boolean isTarget = (metaType == META_LYRIC && options.fixLyric)
                        || (metaType == META_TEXT && options.fixText);
                if (isTarget) {
                    ev.isTargetMeta = true;
                    ev.payload = Arrays.copyOfRange(data, payloadStart, nextPos);
                } else {
                    ev.isTargetMeta = false;
                    ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                }
                events.add(ev);
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                // SysEx event
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int nextPos = lenRes.nextPos + (int) lenRes.value;
                TrackEvent ev = new TrackEvent();
                ev.deltaTime = delta.value;
                ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                events.add(ev);
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                TrackEvent ev = new TrackEvent();
                ev.deltaTime = delta.value;
                ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                events.add(ev);
                pos = nextPos;
            } else if (b < 0x80) {
                // Running status
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    unparsedStart = eventStart;
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                TrackEvent ev = new TrackEvent();
                ev.deltaTime = delta.value;
                ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                events.add(ev);
                pos = nextPos;
            } else {
                // System common / realtime (0xF1..0xFE, excluding F0/F7/FF)
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes;
                if (b == 0xF1 || b == 0xF3) {
                    dataBytes = 1;
                } else if (b == 0xF2) {
                    dataBytes = 2;
                } else {
                    dataBytes = 0;
                }
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                TrackEvent ev = new TrackEvent();
                ev.deltaTime = delta.value;
                ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                events.add(ev);
                pos = nextPos;
            }
        }

        // Fix pass: leading newline stripping, intra-event and cross-event 0D/0A collapsing
        TrackEvent lastLyric = null;
        TrackEvent lastText = null;
        TrackEvent lastTarget = null;
        boolean seenContent = false;
        boolean trackHasLyrics = false;
        int unambiguousTextChords = 0;
        int nonChordTextEvents = 0;
        for (int i = 0; i < events.size(); i++) {
            TrackEvent ev = events.get(i);
            if (ev.metaType == META_LYRIC && ev.hasNonNewlineMetaPayload) {
                trackHasLyrics = true;
            } else if (ev.metaType == META_TEXT && ev.hasNonNewlineMetaPayload) {
                byte[] textPayload = extractMetaPayload(ev);
                if (textPayload != null) {
                    if (isChordEvent(trackName, META_TEXT, textPayload, false)) {
                        unambiguousTextChords++;
                    } else if (!isChordEvent(trackName, META_TEXT, textPayload, true)) {
                        nonChordTextEvents++;
                    }
                }
            }
        }
        boolean textChannelIsChords = trackHasLyrics && unambiguousTextChords >= 4 && nonChordTextEvents == 0;

        byte target = options.targetByte;

        normalizeKaraokeSlashNewlines(events, trackName, textChannelIsChords, target, tr);

        if (options.stripAllRightsReserved) {
            stripAllRightsReservedLines(events, trackName, textChannelIsChords, tr);
        }

        for (int idx = 0; idx < events.size(); idx++) {
            TrackEvent ev = events.get(idx);
            if (ev.removed) {
                continue;
            }
            if (!ev.isTargetMeta) {
                if (ev.hasNonEmptyMetaPayload) {
                    byte[] nonTargetPay = extractMetaPayload(ev);
                    boolean nonTargetChord = nonTargetPay != null
                            && isChordEvent(trackName, ev.metaType, nonTargetPay, textChannelIsChords);
                    if (!nonTargetChord) {
                        if (ev.metaType == META_LYRIC) {
                            lastText = null;
                            if (ev.hasNonNewlineMetaPayload) {
                                lastTarget = null;
                                seenContent = true;
                            }
                        } else if (ev.metaType == META_TEXT) {
                            lastLyric = null;
                            if (ev.hasNonNewlineMetaPayload) {
                                lastTarget = null;
                                seenContent = true;
                            }
                        }
                    }
                }
                continue;
            }

            boolean isChord = isChordEvent(trackName, ev.metaType, ev.payload, textChannelIsChords);

            // 0. Strip leading 0D/0A (and any blank separators before/between them) before the first actual text content
            if (options.stripLeadingNewlines && !seenContent && !isChord && ev.payload.length > 0) {
                int scan = 0;
                int lastLeadNlEnd = 0;
                int leadNlCount = 0;
                while (scan < ev.payload.length) {
                    byte bs = ev.payload[scan];
                    if (isNewline(bs)) {
                        leadNlCount++;
                        scan++;
                        lastLeadNlEnd = scan;
                    } else if (isBlankSeparator(bs)) {
                        scan++;
                    } else {
                        break;
                    }
                }
                if (leadNlCount > 0) {
                    ev.payload = Arrays.copyOfRange(ev.payload, lastLeadNlEnd, ev.payload.length);
                    if (ev.metaType == META_LYRIC) {
                        tr.lyricFixes += leadNlCount;
                    } else {
                        tr.textFixes += leadNlCount;
                    }
                    if (ev.payload.length == 0) {
                        ev.removed = true;
                        continue;
                    }
                }
            }

            // 1. Intra-event pairs / consecutive newline runs (including whitespace-only blank lines between 0D/0A)
            IntraResult ir = collapseIntraEvent(ev.payload, target, options.collapseDuplicates);
            if (ir.fixes > 0) {
                ev.payload = ir.bytes;
                ev.trailingPaired = ir.trailingPaired;
                if (ev.metaType == META_LYRIC) {
                    tr.lyricFixes += ir.fixes;
                } else {
                    tr.textFixes += ir.fixes;
                }
            }

            // 2. Cross-event boundary pair with previous target event
            if (options.fixCrossEvent && !isChord && (options.collapseDuplicates || !ir.leadingPaired)) {
                TrackEvent prev = options.collapseDuplicates
                        ? lastTarget
                        : ((ev.metaType == META_LYRIC) ? lastLyric : lastText);
                if (prev != null && !prev.removed
                        && (options.collapseDuplicates || !prev.trailingPaired)
                        && prev.payload.length > 0 && ev.payload.length > 0) {
                    int prevNlIdx = prev.payload.length - 1;
                    if (options.collapseDuplicates) {
                        while (prevNlIdx >= 0 && isBlankSeparator(prev.payload[prevNlIdx])) {
                            prevNlIdx--;
                        }
                    }
                    int curNlIdx = 0;
                    if (options.collapseDuplicates) {
                        while (curNlIdx < ev.payload.length && isBlankSeparator(ev.payload[curNlIdx])) {
                            curNlIdx++;
                        }
                    }
                    if (prevNlIdx >= 0 && curNlIdx < ev.payload.length) {
                        byte prevLast = prev.payload[prevNlIdx];
                        byte curFirst = ev.payload[curNlIdx];
                        boolean isMixedPair = (prevLast == CR && curFirst == LF) || (prevLast == LF && curFirst == CR);
                        boolean isSamePair = options.collapseDuplicates
                                && ((prevLast == CR && curFirst == CR) || (prevLast == LF && curFirst == LF));
                        if (isMixedPair || isSamePair) {
                            if (prevLast == target) {
                                // Keep prevLast (trim any trailing spaces after prevLast), strip through curFirst
                                if (prevNlIdx + 1 < prev.payload.length) {
                                    prev.payload = Arrays.copyOf(prev.payload, prevNlIdx + 1);
                                }
                                prev.trailingPaired = true;
                                ev.payload = Arrays.copyOfRange(ev.payload, curNlIdx + 1, ev.payload.length);
                                if (ev.payload.length == 0) {
                                    ev.removed = true;
                                }
                            } else if (curFirst == target) {
                                // Keep curFirst, strip prevLast (and any trailing spaces after it)
                                prev.payload = Arrays.copyOf(prev.payload, prevNlIdx);
                                if (prev.payload.length == 0) {
                                    prev.removed = true;
                                }
                                if (curNlIdx > 0) {
                                    ev.payload = Arrays.copyOfRange(ev.payload, curNlIdx, ev.payload.length);
                                }
                                if (ev.payload.length == 1) {
                                    ev.trailingPaired = true;
                                }
                            } else {
                                // Both are non-target (e.g. LF + LF with target CR): replace prevLast with target, strip curFirst
                                prev.payload[prevNlIdx] = target;
                                if (prevNlIdx + 1 < prev.payload.length) {
                                    prev.payload = Arrays.copyOf(prev.payload, prevNlIdx + 1);
                                }
                                prev.trailingPaired = true;
                                ev.payload = Arrays.copyOfRange(ev.payload, curNlIdx + 1, ev.payload.length);
                                if (ev.payload.length == 0) {
                                    ev.removed = true;
                                }
                            }
                            tr.crossEventFixes++;
                            if (ev.metaType == META_LYRIC) {
                                tr.lyricFixes++;
                            } else {
                                tr.textFixes++;
                            }
                        }
                    }
                }
            }

            if (!ev.removed && ev.payload.length > 0) {
                boolean blankOnly = isWhitespaceOrNulOnly(ev.payload);
                if (!isChord && !blankOnly) {
                    if (hasVisibleText(ev.payload)) {
                        seenContent = true;
                    }
                    lastTarget = ev;
                    if (ev.metaType == META_LYRIC) {
                        lastLyric = ev;
                        lastText = null;
                    } else {
                        lastText = ev;
                        lastLyric = null;
                    }
                }
            }
        }

        // 3. Final pass: convert any remaining standalone non-target newline bytes (0A -> 0D)
        for (int idx = 0; idx < events.size(); idx++) {
            TrackEvent ev = events.get(idx);
            if (!ev.isTargetMeta || ev.removed || ev.payload.length == 0) {
                continue;
            }
            int converted = 0;
            for (int k = 0; k < ev.payload.length; k++) {
                if (isNewline(ev.payload[k]) && ev.payload[k] != target) {
                    ev.payload[k] = target;
                    converted++;
                }
            }
            if (converted > 0) {
                if (ev.metaType == META_LYRIC) {
                    tr.lyricFixes += converted;
                } else {
                    tr.textFixes += converted;
                }
            }
        }

        if (options.autoInsertNewlines) {
            insertAutoNewlines(events, trackName, textChannelIsChords, division, options, tr);
        }

        if (options.stripLeadingLineSpaces) {
            stripLeadingSpacesAtLineStarts(events, trackName, textChannelIsChords, tr);
        }

        if (options.accentsToApostrophe || options.uppercaseOutput) {
            for (int idx = 0; idx < events.size(); idx++) {
                TrackEvent ev = events.get(idx);
                if (ev.removed || !ev.isTargetMeta || ev.payload == null || ev.payload.length == 0) {
                    continue;
                }
                if (isSoftKaraokeMetadata(ev.metaType, ev.payload)
                        || isChordEvent(trackName, ev.metaType, ev.payload, textChannelIsChords)) {
                    continue;
                }
                String s = new String(ev.payload, MIDI_TEXT_CHARSET);
                String transformed = s;
                if (options.accentsToApostrophe) {
                    transformed = convertAccentsToApostrophe(transformed);
                }
                if (options.uppercaseOutput) {
                    transformed = transformed.toUpperCase(Locale.ITALIAN);
                }
                if (transformed.equals(s)) {
                    continue;
                }
                byte[] outBytes = transformed.getBytes(MIDI_TEXT_CHARSET);
                if (!Arrays.equals(ev.payload, outBytes)) {
                    ev.payload = outBytes;
                    if (ev.metaType == META_LYRIC) {
                        tr.lyricFixes++;
                    } else {
                        tr.textFixes++;
                    }
                }
            }
        }

        if (tr.lyricFixes + tr.textFixes == 0) {
            tr.modified = false;
            return tr;
        }

        // Find last non-removed event so we know whether removed events can fold deltaTime forward
        int lastKeptIdx = -1;
        for (int i = events.size() - 1; i >= 0; i--) {
            if (!events.get(i).removed) {
                lastKeptIdx = i;
                break;
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start);
        long pendingDelta = 0;

        for (int i = 0; i < events.size(); i++) {
            TrackEvent ev = events.get(i);
            if (ev.removed) {
                if (i < lastKeptIdx) {
                    pendingDelta += ev.deltaTime;
                    continue;
                }
                // No subsequent event to fold deltaTime into; emit empty meta event to preserve timing
                writeVlq(out, ev.deltaTime + pendingDelta);
                pendingDelta = 0;
                out.write(0xFF);
                out.write(ev.metaType);
                out.write(0x00);
            } else {
                writeVlq(out, ev.deltaTime + pendingDelta);
                pendingDelta = 0;
                if (ev.isTargetMeta) {
                    out.write(0xFF);
                    out.write(ev.metaType);
                    writeVlq(out, ev.payload.length);
                    out.write(ev.payload, 0, ev.payload.length);
                } else {
                    out.write(ev.rawBody, 0, ev.rawBody.length);
                }
            }
        }

        if (unparsedStart >= 0 && unparsedStart < end) {
            out.write(data, unparsedStart, end - unparsedStart);
        }

        tr.modified = true;
        tr.newTrackBytes = out.toByteArray();
        return tr;
    }

    public static String convertAccentsToApostrophe(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        StringBuilder sb = null;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            char base = accentedVowelBase(c);
            if (base != 0) {
                if (sb == null) {
                    sb = new StringBuilder(len + 8);
                    sb.append(text, 0, i);
                }
                sb.append(base).append('\'');
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return (sb != null) ? sb.toString() : text;
    }

    private static char accentedVowelBase(char c) {
        switch (c) {
            case '\u00E0': case '\u00E1': case '\u00E2': case '\u00E3': case '\u00E4': case '\u00E5':
                return 'a';
            case '\u00C0': case '\u00C1': case '\u00C2': case '\u00C3': case '\u00C4': case '\u00C5':
                return 'A';
            case '\u00E8': case '\u00E9': case '\u00EA': case '\u00EB':
                return 'e';
            case '\u00C8': case '\u00C9': case '\u00CA': case '\u00CB':
                return 'E';
            case '\u00EC': case '\u00ED': case '\u00EE': case '\u00EF':
                return 'i';
            case '\u00CC': case '\u00CD': case '\u00CE': case '\u00CF':
                return 'I';
            case '\u00F2': case '\u00F3': case '\u00F4': case '\u00F5': case '\u00F6':
                return 'o';
            case '\u00D2': case '\u00D3': case '\u00D4': case '\u00D5': case '\u00D6':
                return 'O';
            case '\u00F9': case '\u00FA': case '\u00FB': case '\u00FC':
                return 'u';
            case '\u00D9': case '\u00DA': case '\u00DB': case '\u00DC':
                return 'U';
            case '\u00FD': case '\u00FF':
                return 'y';
            case '\u00DD':
                return 'Y';
            default:
                return 0;
        }
    }

    private static final class IntraResult {
        final byte[] bytes;
        final int fixes;
        final boolean leadingPaired;
        final boolean trailingPaired;

        IntraResult(byte[] bytes, int fixes, boolean leadingPaired, boolean trailingPaired) {
            this.bytes = bytes;
            this.fixes = fixes;
            this.leadingPaired = leadingPaired;
            this.trailingPaired = trailingPaired;
        }
    }

    private static boolean isNewline(byte b) {
        return b == CR || b == LF;
    }

    private static boolean isBlankSeparator(byte b) {
        return b == 0x20 || b == 0x09 || b == 0x00;
    }

    private static boolean isWin1252Letter(int b) {
        return (b >= 'A' && b <= 'Z')
                || (b >= 'a' && b <= 'z')
                || (b >= 0xC0 && b <= 0xFF && b != 0xD7 && b != 0xF7)
                || b == 0x8A || b == 0x8C || b == 0x8E
                || b == 0x9A || b == 0x9C || b == 0x9E || b == 0x9F;
    }

    private static boolean isWin1252AlphaNum(int b) {
        return (b >= '0' && b <= '9') || isWin1252Letter(b);
    }

    /**
     * Identifica i byte '/' (a capo) e '\' (fine paragrafo) usati come marcatori
     * di ritorno a capo nei formati karaoke (es. Soft Karaoke .kar), preservando
     * gli slash interni a parole/frazioni/percorsi (es. "1/2", "Text/Setup").
     * Per Solton, '<' viene trattato come inizio riga solo se seguito da lettera
     * senza '>' di chiusura (preservando emoticon/tag come "<3" o "<verse>").
     */
    private static boolean[] findKaraokeSlashNewlines(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return null;
        }
        boolean hasSlash = false;
        for (int i = 0; i < payload.length; i++) {
            if (payload[i] == '/' || payload[i] == '\\' || payload[i] == '<') {
                hasSlash = true;
                break;
            }
        }
        if (!hasSlash) {
            return null;
        }
        int n = payload.length;
        boolean[] marks = new boolean[n];
        boolean any = false;

        // 1. Marcatori '/' o '\' (Soft Karaoke) o '<' (Solton) all'inizio evento
        int i = 0;
        while (i < n) {
            byte b = payload[i];
            if (b == '/' || b == '\\') {
                marks[i] = true;
                any = true;
                i++;
            } else if (b == '<') {
                boolean isSoltonTag = false;
                if (i + 1 < n && isWin1252Letter(payload[i + 1] & 0xFF)) {
                    boolean hasClosing = false;
                    for (int t = i + 2; t < n; t++) {
                        if (payload[t] == '>') {
                            hasClosing = true;
                            break;
                        }
                    }
                    isSoltonTag = !hasClosing;
                }
                if (isSoltonTag) {
                    marks[i] = true;
                    any = true;
                    i++;
                }
                break;
            } else if (isBlankSeparator(b) || isNewline(b)) {
                i++;
            } else {
                break;
            }
        }

        // 2. Backslash '\' ovunque e '/' adiacente a 0D/0A o a un altro marcatore
        for (int k = 0; k < n; k++) {
            byte b = payload[k];
            if (b == '\\') {
                if (!marks[k]) {
                    marks[k] = true;
                    any = true;
                }
            } else if (b == '/' && !marks[k]) {
                boolean adjNl = (k > 0 && (isNewline(payload[k - 1]) || marks[k - 1]))
                        || (k + 1 < n && isNewline(payload[k + 1]));
                if (adjNl) {
                    marks[k] = true;
                    any = true;
                }
            }
        }

        // 3. Marcatori in coda (per '/' solo se non preceduto da lettera/cifra, es. "xt/")
        int j = n - 1;
        while (j >= 0) {
            byte b = payload[j];
            if (b == '\\') {
                if (!marks[j]) {
                    marks[j] = true;
                    any = true;
                }
                j--;
            } else if (b == '/') {
                if (j == 0 || !isWin1252AlphaNum(payload[j - 1] & 0xFF)) {
                    if (!marks[j]) {
                        marks[j] = true;
                        any = true;
                    }
                    j--;
                } else {
                    break;
                }
            } else if (isBlankSeparator(b) || isNewline(b)) {
                j--;
            } else {
                break;
            }
        }

        return any ? marks : null;
    }

    private static void normalizeKaraokeSlashNewlines(List<TrackEvent> events, String trackName,
                                                      boolean textChannelIsChords, byte target,
                                                      TrackResult tr) {
        for (int idx = 0; idx < events.size(); idx++) {
            TrackEvent ev = events.get(idx);
            if (ev.removed || !ev.isTargetMeta || ev.payload == null || ev.payload.length == 0) {
                continue;
            }
            if (isSoftKaraokeMetadata(ev.metaType, ev.payload)
                    || isChordEvent(trackName, ev.metaType, ev.payload, textChannelIsChords)) {
                continue;
            }
            boolean[] marks = findKaraokeSlashNewlines(ev.payload);
            if (marks == null) {
                continue;
            }
            byte[] copy = Arrays.copyOf(ev.payload, ev.payload.length);
            int converted = 0;
            for (int k = 0; k < copy.length; k++) {
                if (marks[k]) {
                    copy[k] = target;
                    converted++;
                }
            }
            if (converted > 0) {
                ev.payload = copy;
                if (ev.metaType == META_LYRIC) {
                    tr.lyricFixes += converted;
                } else {
                    tr.textFixes += converted;
                }
            }
        }
    }

    private static boolean isWhitespaceOrNulOnly(byte[] payload) {
        for (int i = 0; i < payload.length; i++) {
            if (!isBlankSeparator(payload[i])) {
                return false;
            }
        }
        return payload.length > 0;
    }

    private static boolean hasVisibleText(byte[] payload) {
        for (int i = 0; i < payload.length; i++) {
            if (!isNewline(payload[i]) && !isBlankSeparator(payload[i])) {
                return true;
            }
        }
        return false;
    }

    private static IntraResult collapseIntraEvent(byte[] payload, byte target, boolean collapseDuplicates) {
        int len = payload.length;
        if (len < 2) {
            return new IntraResult(payload, 0, false, false);
        }

        int fixes = 0;
        byte[] buf = null;
        int outPos = 0;
        boolean firstWasCollapsed = false;
        boolean lastWasCollapsed = false;

        int i = 0;
        while (i < len) {
            byte b0 = payload[i];
            if (collapseDuplicates && isNewline(b0)) {
                int j = i + 1;
                int lastNlEnd = j;
                int nlCount = 1;
                while (j < len) {
                    byte bj = payload[j];
                    if (isNewline(bj)) {
                        nlCount++;
                        j++;
                        lastNlEnd = j;
                    } else if (isBlankSeparator(bj)) {
                        j++;
                    } else {
                        break;
                    }
                }
                if (nlCount >= 2) {
                    if (i == 0) {
                        firstWasCollapsed = true;
                    }
                    if (buf == null) {
                        buf = new byte[len];
                        System.arraycopy(payload, 0, buf, 0, i);
                        outPos = i;
                    }
                    buf[outPos++] = target;
                    fixes += (nlCount - 1);
                    i = lastNlEnd;
                    lastWasCollapsed = true;
                    continue;
                }
            } else if (!collapseDuplicates && i + 1 < len) {
                byte b1 = payload[i + 1];
                if ((b0 == CR && b1 == LF) || (b0 == LF && b1 == CR)) {
                    if (i == 0) {
                        firstWasCollapsed = true;
                    }
                    if (buf == null) {
                        buf = new byte[len];
                        System.arraycopy(payload, 0, buf, 0, i);
                        outPos = i;
                    }
                    buf[outPos++] = target;
                    fixes++;
                    i += 2;
                    lastWasCollapsed = true;
                    continue;
                }
            }
            if (buf != null) {
                buf[outPos++] = b0;
            }
            i++;
            lastWasCollapsed = false;
        }

        if (fixes == 0) {
            return new IntraResult(payload, 0, false, false);
        }
        return new IntraResult(Arrays.copyOf(buf, outPos), fixes, firstWasCollapsed, lastWasCollapsed);
    }

    private static final class VlqResult {
        boolean ok;
        long value;
        int nextPos;
    }

    private static VlqResult readVlq(byte[] data, int pos, int end) {
        VlqResult r = new VlqResult();
        long value = 0;
        int count = 0;
        while (pos < end && count < 4) {
            int b = data[pos++] & 0xFF;
            value = (value << 7) | (b & 0x7F);
            count++;
            if ((b & 0x80) == 0) {
                r.ok = true;
                r.value = value;
                r.nextPos = pos;
                return r;
            }
        }
        r.ok = false;
        return r;
    }

    private static void writeVlq(ByteArrayOutputStream out, long value) {
        if (value < 0) {
            value = 0;
        }
        byte[] tmp = new byte[5];
        int n = 0;
        tmp[n++] = (byte) (value & 0x7F);
        value >>>= 7;
        while (value > 0) {
            tmp[n++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        for (int i = n - 1; i >= 0; i--) {
            out.write(tmp[i]);
        }
    }

    private static boolean matchesAscii(byte[] data, int offset, String ascii) {
        if (offset < 0 || offset + ascii.length() > data.length) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if ((data[offset + i] & 0xFF) != ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static long readUInt32BE(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 24)
                | ((long) (data[offset + 1] & 0xFF) << 16)
                | ((long) (data[offset + 2] & 0xFF) << 8)
                | ((long) (data[offset + 3] & 0xFF));
    }

    private static void writeUInt32BE(ByteArrayOutputStream out, long v) {
        out.write((int) ((v >>> 24) & 0xFF));
        out.write((int) ((v >>> 16) & 0xFF));
        out.write((int) ((v >>> 8) & 0xFF));
        out.write((int) (v & 0xFF));
    }

    private static long readUInt32LE(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF))
                | ((long) (data[offset + 1] & 0xFF) << 8)
                | ((long) (data[offset + 2] & 0xFF) << 16)
                | ((long) (data[offset + 3] & 0xFF) << 24);
    }

    public static final class PreviewEvent {
        public final long tick;
        public final int trackIndex;
        public final int eventIndex;
        public final int seq;
        public final int metaType;
        public final boolean chord;
        public final byte[] payload;

        public PreviewEvent(long tick, int trackIndex, int eventIndex, int seq,
                            int metaType, boolean chord, byte[] payload) {
            this.tick = tick;
            this.trackIndex = trackIndex;
            this.eventIndex = eventIndex;
            this.seq = seq;
            this.metaType = metaType;
            this.chord = chord;
            this.payload = payload;
        }

        public long key() {
            return (((long) trackIndex) << 32) | (eventIndex & 0xFFFFFFFFL);
        }
    }

    public static final class PreviewData {
        public final Result fixResult;
        public final byte[] baseAfterBytes;
        public final List<PreviewEvent> beforeEvents;
        public final List<PreviewEvent> afterEvents;
        public final String beforeText;
        public final String afterText;
        public final String beforeMarkers;
        public final String afterMarkers;
        public final int beforeLines;
        public final int afterLines;
        public final int eventCount;
        public final int hiddenChordCount;
        public final InputLyricSource detectedSource;
        public final boolean wordBoxOnlyQuestionMarks;

        public PreviewData(Result fixResult, byte[] baseAfterBytes,
                           List<PreviewEvent> beforeEvents, List<PreviewEvent> afterEvents,
                           String beforeText, String afterText,
                           String beforeMarkers, String afterMarkers,
                           int beforeLines, int afterLines, int eventCount, int hiddenChordCount) {
            this(fixResult, baseAfterBytes, beforeEvents, afterEvents,
                    beforeText, afterText, beforeMarkers, afterMarkers,
                    beforeLines, afterLines, eventCount, hiddenChordCount, null, false);
        }

        public PreviewData(Result fixResult, byte[] baseAfterBytes,
                           List<PreviewEvent> beforeEvents, List<PreviewEvent> afterEvents,
                           String beforeText, String afterText,
                           String beforeMarkers, String afterMarkers,
                           int beforeLines, int afterLines, int eventCount, int hiddenChordCount,
                           InputLyricSource detectedSource, boolean wordBoxOnlyQuestionMarks) {
            this.fixResult = fixResult;
            this.baseAfterBytes = baseAfterBytes;
            this.beforeEvents = beforeEvents;
            this.afterEvents = afterEvents;
            this.beforeText = beforeText;
            this.afterText = afterText;
            this.beforeMarkers = beforeMarkers;
            this.afterMarkers = afterMarkers;
            this.beforeLines = beforeLines;
            this.afterLines = afterLines;
            this.eventCount = eventCount;
            this.hiddenChordCount = hiddenChordCount;
            this.detectedSource = detectedSource;
            this.wordBoxOnlyQuestionMarks = wordBoxOnlyQuestionMarks;
        }
    }

    private static final Charset MIDI_TEXT_CHARSET = resolveMidiCharset();

    private static final Pattern ALL_RIGHTS_RESERVED_LINE = Pattern.compile(
            "(?iu)^[^\\p{L}\\p{N}]*all\\s+rights?\\s+reserved[^\\p{L}\\p{N}]*$");

    private static byte[] extractMetaPayload(TrackEvent ev) {
        if (ev.isTargetMeta) {
            return ev.payload;
        }
        if (ev.rawBody == null || ev.rawBody.length <= 2) {
            return null;
        }
        VlqResult len = readVlq(ev.rawBody, 2, ev.rawBody.length);
        if (len == null || len.nextPos + len.value > ev.rawBody.length) {
            return null;
        }
        return Arrays.copyOfRange(ev.rawBody, len.nextPos, len.nextPos + (int) len.value);
    }

    private static final class EventSlice {
        final TrackEvent event;
        final int start;
        final int end;

        EventSlice(TrackEvent event, int start, int end) {
            this.event = event;
            this.start = start;
            this.end = end;
        }
    }

    private static void stripAllRightsReservedLines(List<TrackEvent> events, String trackName,
                                                    boolean textChannelIsChords, TrackResult tr) {
        Map<TrackEvent, List<int[]>> cutsByEvent = new LinkedHashMap<TrackEvent, List<int[]>>();
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
        List<EventSlice> lineSlices = new ArrayList<EventSlice>();
        boolean lineTainted = false;

        for (int i = 0; i < events.size(); i++) {
            TrackEvent ev = events.get(i);
            if (ev.removed) {
                continue;
            }
            if (!ev.isTargetMeta) {
                if ((ev.metaType == META_LYRIC || ev.metaType == META_TEXT) && ev.hasNonEmptyMetaPayload) {
                    byte[] nonTargetPayload = extractMetaPayload(ev);
                    if (nonTargetPayload != null && nonTargetPayload.length > 0
                            && !isSoftKaraokeMetadata(ev.metaType, nonTargetPayload)
                            && !isChordEvent(trackName, ev.metaType, nonTargetPayload, textChannelIsChords)) {
                        // Do not match a line split across or prefixed by a disabled Lyric/Text event.
                        lineBuf.reset();
                        lineSlices.clear();
                        int lastNonBlank = nonTargetPayload.length - 1;
                        while (lastNonBlank >= 0 && isBlankSeparator(nonTargetPayload[lastNonBlank])) {
                            lastNonBlank--;
                        }
                        lineTainted = (lastNonBlank >= 0 && !isNewline(nonTargetPayload[lastNonBlank]));
                    }
                }
                continue;
            }
            if (ev.payload == null || ev.payload.length == 0) {
                continue;
            }
            if (isSoftKaraokeMetadata(ev.metaType, ev.payload)
                    || isChordEvent(trackName, ev.metaType, ev.payload, textChannelIsChords)) {
                continue;
            }

            int pos = 0;
            int len = ev.payload.length;
            while (pos < len) {
                int nlPos = -1;
                for (int k = pos; k < len; k++) {
                    if (isNewline(ev.payload[k])) {
                        nlPos = k;
                        break;
                    }
                }
                if (nlPos < 0) {
                    if (!lineTainted) {
                        lineBuf.write(ev.payload, pos, len - pos);
                        lineSlices.add(new EventSlice(ev, pos, len));
                    }
                    pos = len;
                } else {
                    if (!lineTainted && nlPos > pos) {
                        lineBuf.write(ev.payload, pos, nlPos - pos);
                        lineSlices.add(new EventSlice(ev, pos, nlPos));
                    }
                    int afterNl = nlPos;
                    while (afterNl < len && isNewline(ev.payload[afterNl])) {
                        afterNl++;
                    }
                    if (!lineTainted && matchesAllRightsReservedLine(lineBuf)) {
                        lineSlices.add(new EventSlice(ev, nlPos, afterNl));
                        recordLineCuts(lineSlices, cutsByEvent);
                    }
                    lineBuf.reset();
                    lineSlices.clear();
                    lineTainted = false;
                    pos = afterNl;
                }
            }
        }

        // Handle final line with no trailing newline
        if (!lineTainted && matchesAllRightsReservedLine(lineBuf)) {
            recordLineCuts(lineSlices, cutsByEvent);
        }

        for (Map.Entry<TrackEvent, List<int[]>> entry : cutsByEvent.entrySet()) {
            TrackEvent ev = entry.getKey();
            List<int[]> cuts = entry.getValue();
            if (cuts.isEmpty() || ev.payload == null) {
                continue;
            }
            ByteArrayOutputStream kept = new ByteArrayOutputStream(ev.payload.length);
            int cursor = 0;
            for (int c = 0; c < cuts.size(); c++) {
                int[] range = cuts.get(c);
                if (range[0] > cursor) {
                    kept.write(ev.payload, cursor, range[0] - cursor);
                }
                if (range[1] > cursor) {
                    cursor = range[1];
                }
            }
            if (cursor < ev.payload.length) {
                kept.write(ev.payload, cursor, ev.payload.length - cursor);
            }
            byte[] nextPayload = kept.toByteArray();
            if (nextPayload.length == 0) {
                ev.removed = true;
            } else {
                ev.payload = nextPayload;
            }
            if (ev.metaType == META_LYRIC) {
                tr.lyricFixes++;
            } else {
                tr.textFixes++;
            }
        }
    }

    private static void stripLeadingSpacesAtLineStarts(List<TrackEvent> events, String trackName,
                                                       boolean textChannelIsChords, TrackResult tr) {
        boolean atLineStart = true;
        for (int i = 0; i < events.size(); i++) {
            TrackEvent ev = events.get(i);
            if (ev.removed) {
                continue;
            }
            if (!ev.isTargetMeta) {
                continue;
            }
            if (ev.payload == null || ev.payload.length == 0) {
                continue;
            }
            if (isSoftKaraokeMetadata(ev.metaType, ev.payload)
                    || isChordEvent(trackName, ev.metaType, ev.payload, textChannelIsChords)) {
                continue;
            }

            ByteArrayOutputStream kept = null;
            int removedSpaces = 0;
            for (int k = 0; k < ev.payload.length; k++) {
                byte b = ev.payload[k];
                if (atLineStart && b == ' ') {
                    if (kept == null) {
                        kept = new ByteArrayOutputStream(ev.payload.length);
                        if (k > 0) {
                            kept.write(ev.payload, 0, k);
                        }
                    }
                    removedSpaces++;
                    continue;
                }
                if (kept != null) {
                    kept.write(b);
                }
                if (isNewline(b)) {
                    atLineStart = true;
                } else if (b != 0x00) {
                    atLineStart = false;
                }
            }
            if (removedSpaces > 0) {
                byte[] nextPayload = kept.toByteArray();
                if (nextPayload.length == 0) {
                    ev.removed = true;
                } else {
                    ev.payload = nextPayload;
                }
                if (ev.metaType == META_LYRIC) {
                    tr.lyricFixes += removedSpaces;
                } else {
                    tr.textFixes += removedSpaces;
                }
            }
        }
    }

    private static boolean matchesAllRightsReservedLine(ByteArrayOutputStream lineBuf) {
        if (lineBuf.size() == 0) {
            return false;
        }
        String line = new String(lineBuf.toByteArray(), MIDI_TEXT_CHARSET)
                .replace("\0", "")
                .trim();
        return !line.isEmpty() && ALL_RIGHTS_RESERVED_LINE.matcher(line).matches();
    }

    private static void recordLineCuts(List<EventSlice> slices, Map<TrackEvent, List<int[]>> cutsByEvent) {
        for (int i = 0; i < slices.size(); i++) {
            EventSlice s = slices.get(i);
            if (s.end <= s.start) {
                continue;
            }
            List<int[]> list = cutsByEvent.get(s.event);
            if (list == null) {
                list = new ArrayList<int[]>();
                cutsByEvent.put(s.event, list);
            }
            list.add(new int[]{s.start, s.end});
        }
    }

    private static void insertAutoNewlines(List<TrackEvent> events, String trackName,
                                           boolean textChannelIsChords, int division,
                                           Options options, TrackResult tr) {
        int maxChars = Math.max(8, options.autoNewlineMaxChars);
        int gapThresholdMs = Math.max(50, options.autoNewlineGapMs);
        byte target = options.targetByte;

        boolean isSmpte = (division & 0x8000) != 0;
        double smpteMsPerTick = 1.0;
        int ppqn = 480;
        if (isSmpte) {
            int rawFps = -(byte) ((division >> 8) & 0xFF);
            double fps = (rawFps == 29) ? 29.97 : Math.max(1, rawFps);
            int tpf = Math.max(1, division & 0xFF);
            smpteMsPerTick = 1000.0 / (fps * tpf);
        } else {
            ppqn = (division > 0) ? division : 480;
        }

        long tempoUsPerQuarter = 500000L; // 120 BPM default
        double currentMs = 0.0;

        int lineLen = 0;
        double prevEventMs = -1.0;
        boolean prevEndedWithBreakable = true;
        TrackEvent lastWordStartEv = null;
        int lastWordStartLen = 0;

        for (int i = 0; i < events.size(); i++) {
            TrackEvent ev = events.get(i);
            if (ev.deltaTime > 0) {
                if (isSmpte) {
                    currentMs += ev.deltaTime * smpteMsPerTick;
                } else {
                    currentMs += (ev.deltaTime * (double) tempoUsPerQuarter) / (ppqn * 1000.0);
                }
            }

            // Update tempo map on Set Tempo (FF 51 03 tt tt tt)
            if (!ev.isTargetMeta && ev.metaType == 0x51 && ev.rawBody != null && ev.rawBody.length >= 6
                    && (ev.rawBody[0] & 0xFF) == 0xFF && (ev.rawBody[1] & 0xFF) == 0x51
                    && (ev.rawBody[2] & 0xFF) == 0x03) {
                tempoUsPerQuarter = ((ev.rawBody[3] & 0xFFL) << 16)
                        | ((ev.rawBody[4] & 0xFFL) << 8)
                        | (ev.rawBody[5] & 0xFFL);
                if (tempoUsPerQuarter <= 0) {
                    tempoUsPerQuarter = 500000L;
                }
            }

            if (ev.removed || !ev.isTargetMeta || ev.payload == null || ev.payload.length == 0) {
                continue;
            }
            if (isChordEvent(trackName, ev.metaType, ev.payload, textChannelIsChords)) {
                continue;
            }

            if (!hasVisibleText(ev.payload)) {
                if (containsAnyNewline(ev.payload)) {
                    lineLen = 0;
                    lastWordStartEv = null;
                    lastWordStartLen = 0;
                    prevEndedWithBreakable = true;
                } else {
                    lineLen += countDisplayChars(ev.payload, 0, ev.payload.length);
                    prevEndedWithBreakable = true;
                }
                continue;
            }

            // Does this event already begin with a newline?
            if (startsWithNewlineAfterBlanks(ev.payload)) {
                lineLen = 0;
                lastWordStartEv = null;
                lastWordStartLen = 0;
                prevEndedWithBreakable = true;
                wrapLongSegmentsInEvent(ev, maxChars, target, tr);
                lineLen = charsAfterLastNewline(ev.payload);
                prevEventMs = currentMs;
                prevEndedWithBreakable = endsWithBreakableChar(ev.payload);
                continue;
            }

            int firstSegLen = charsBeforeFirstNewline(ev.payload);
            boolean startsNewWord = prevEndedWithBreakable || startsWithSpace(ev.payload);
            boolean insertedBreakBeforeCurrent = false;

            if (lineLen > 0 && prevEventMs >= 0.0 && (currentMs - prevEventMs) >= gapThresholdMs) {
                prependNewlineTrimSpaces(ev, target, tr);
                lineLen = 0;
                lastWordStartEv = null;
                lastWordStartLen = 0;
                insertedBreakBeforeCurrent = true;
            } else if (lineLen > 0 && lineLen + firstSegLen > maxChars) {
                if (startsNewWord) {
                    prependNewlineTrimSpaces(ev, target, tr);
                    lineLen = 0;
                    lastWordStartEv = null;
                    lastWordStartLen = 0;
                    insertedBreakBeforeCurrent = true;
                } else if (lastWordStartEv != null && lastWordStartLen > 0) {
                    int trimmed = prependNewlineTrimSpaces(lastWordStartEv, target, tr);
                    lineLen = Math.max(0, lineLen - lastWordStartLen - trimmed);
                    lastWordStartEv = null;
                    lastWordStartLen = 0;
                    if (lineLen > 0 && lineLen + firstSegLen > maxChars) {
                        prependNewlineTrimSpaces(ev, target, tr);
                        lineLen = 0;
                        insertedBreakBeforeCurrent = true;
                    }
                } else {
                    prependNewlineTrimSpaces(ev, target, tr);
                    lineLen = 0;
                    lastWordStartEv = null;
                    lastWordStartLen = 0;
                    insertedBreakBeforeCurrent = true;
                }
            }

            wrapLongSegmentsInEvent(ev, maxChars, target, tr);

            if (containsNewlineAfterFirstByte(ev.payload)) {
                lineLen = charsAfterLastNewline(ev.payload);
                lastWordStartEv = null;
                lastWordStartLen = 0;
            } else {
                int added = insertedBreakBeforeCurrent
                        ? charsAfterLastNewline(ev.payload)
                        : countDisplayChars(ev.payload, 0, ev.payload.length);
                if (!insertedBreakBeforeCurrent && lineLen > 0 && startsNewWord) {
                    lastWordStartEv = ev;
                    lastWordStartLen = lineLen;
                }
                lineLen += added;
            }
            prevEventMs = currentMs;
            prevEndedWithBreakable = endsWithBreakableChar(ev.payload);
        }
    }

    private static boolean containsAnyNewline(byte[] payload) {
        for (int i = 0; i < payload.length; i++) {
            if (isNewline(payload[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsNewlineAfterFirstByte(byte[] payload) {
        for (int i = 1; i < payload.length; i++) {
            if (isNewline(payload[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean startsWithNewlineAfterBlanks(byte[] payload) {
        for (int i = 0; i < payload.length; i++) {
            if (isNewline(payload[i])) {
                return true;
            }
            if (!isBlankSeparator(payload[i])) {
                return false;
            }
        }
        return false;
    }

    private static boolean startsWithSpace(byte[] payload) {
        return payload.length > 0 && isBlankSeparator(payload[0]);
    }

    private static boolean endsWithBreakableChar(byte[] payload) {
        if (payload.length == 0) {
            return true;
        }
        byte last = payload[payload.length - 1];
        return isNewline(last) || isBlankSeparator(last) || last == (byte) '-';
    }

    private static int countDisplayChars(byte[] payload, int from, int to) {
        int count = 0;
        for (int i = from; i < to; i++) {
            byte b = payload[i];
            if (b != 0 && !isNewline(b)) {
                count++;
            }
        }
        return count;
    }

    private static int charsBeforeFirstNewline(byte[] payload) {
        int count = 0;
        for (int i = 0; i < payload.length; i++) {
            byte b = payload[i];
            if (isNewline(b)) {
                break;
            }
            if (b != 0) {
                count++;
            }
        }
        return count;
    }

    private static int charsAfterLastNewline(byte[] payload) {
        int lastNl = -1;
        for (int i = 0; i < payload.length; i++) {
            if (isNewline(payload[i])) {
                lastNl = i;
            }
        }
        return countDisplayChars(payload, lastNl + 1, payload.length);
    }

    private static int prependNewlineTrimSpaces(TrackEvent ev, byte target, TrackResult tr) {
        int skip = 0;
        while (skip < ev.payload.length && ev.payload[skip] == (byte) ' ') {
            skip++;
        }
        int keepLen = ev.payload.length - skip;
        byte[] updated = new byte[1 + keepLen];
        updated[0] = target;
        if (keepLen > 0) {
            System.arraycopy(ev.payload, skip, updated, 1, keepLen);
        }
        ev.payload = updated;
        if (ev.metaType == META_LYRIC) {
            tr.lyricFixes++;
        } else {
            tr.textFixes++;
        }
        return skip;
    }

    private static void wrapLongSegmentsInEvent(TrackEvent ev, int maxChars, byte target, TrackResult tr) {
        byte[] p = ev.payload;
        if (p == null || p.length <= maxChars) {
            return;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(p.length + 8);
        int inserted = 0;
        int segStart = 0;
        int i = 0;
        while (i <= p.length) {
            if (i == p.length || isNewline(p[i])) {
                int segLen = i - segStart;
                if (segLen > maxChars) {
                    int cur = segStart;
                    while (i - cur > maxChars) {
                        int breakAt = -1;
                        for (int k = cur + maxChars; k > cur; k--) {
                            if (p[k] == (byte) ' ') {
                                breakAt = k;
                                break;
                            }
                        }
                        if (breakAt > cur) {
                            int nextNonSpace = breakAt + 1;
                            while (nextNonSpace < i && p[nextNonSpace] == (byte) ' ') {
                                nextNonSpace++;
                            }
                            out.write(p, cur, breakAt - cur);
                            if (nextNonSpace < i) {
                                out.write(target);
                                inserted++;
                            }
                            cur = nextNonSpace;
                        } else {
                            out.write(p, cur, maxChars);
                            out.write(target);
                            inserted++;
                            cur += maxChars;
                        }
                    }
                    if (cur < i) {
                        out.write(p, cur, i - cur);
                    }
                } else if (segLen > 0) {
                    out.write(p, segStart, segLen);
                }
                if (i < p.length) {
                    out.write(p[i]);
                }
                segStart = i + 1;
            }
            i++;
        }
        if (inserted > 0) {
            ev.payload = out.toByteArray();
            if (ev.metaType == META_LYRIC) {
                tr.lyricFixes += inserted;
            } else {
                tr.textFixes += inserted;
            }
        }
    }

    private static final Pattern ENGLISH_CHORD = Pattern.compile(
            "^[A-G]([#b\u266f\u266d])?((\\s*(1\\+2\\+5|1\\+5|1\\+8))|(\\s*(maj|Maj|min|dim|aug|sus|add|m|M|\\+|-|\u00b0|\u00f8|\u0394))?(\\s*(6/9|2|4|5|6|7|9|11|13))?"
                    + "(\\s*((maj|Maj|min|dim|aug|sus|add|m|\\+|-|#5|b5|#9|b9|#11|b13|-5|\\+5|-9|\\+9)(6/9|2|4|5|6|7|9|11|13)?|\\([#b\\d+\\-a-zA-Z]+\\)))*)"
                    + "(\\s*/\\s*[A-G][#b\u266f\u266d]?)?$");

    private static final Pattern ITALIAN_CHORD = Pattern.compile(
            "^(?i)(do|re|mi|fa|sol|la|si)([#b\u266f\u266d])?(\\s*(maj|min|dim|aug|sus|add|m|\\+|-|\u00b0))?"
                    + "(\\s*(6/9|2|4|5|6|7|9|11|13))?(\\s*((sus|add|dim|aug|#5|b5|#9|b9)(6/9|2|4|5|6|7|9|11|13)?|\\([#b\\d+\\-]+\\)))?"
                    + "(\\s*/\\s*(do|re|mi|fa|sol|la|si)[#b\u266f\u266d]?)?$");

    private static Charset resolveMidiCharset() {
        try {
            return Charset.forName("windows-1252");
        } catch (Exception e) {
            return StandardCharsets.ISO_8859_1;
        }
    }

    private static TrackSourceInfo detectFileSources(byte[] data) {
        TrackSourceInfo total = new TrackSourceInfo();
        byte[] smf = unwrapSmfForPreview(data);
        if (smf == null || smf.length < 14 || !matchesAscii(smf, 0, "MThd")) {
            return total;
        }
        long headerLen = readUInt32BE(smf, 4);
        if (headerLen < 6 || 8L + headerLen > smf.length) {
            return total;
        }
        int pos = (int) (8L + headerLen);
        while (pos + 8 <= smf.length) {
            boolean isMTrk = matchesAscii(smf, pos, "MTrk");
            long chunkLenLong = readUInt32BE(smf, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > smf.length) {
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            if (isMTrk) {
                TrackSourceInfo ti = detectTrackSources(smf, payloadStart, payloadStart + chunkLen);
                total.hasAnyWordBox |= ti.hasAnyWordBox;
                total.hasValidWordBox |= ti.hasValidWordBox;
                total.hasLyric |= ti.hasLyric;
                total.hasText |= ti.hasText;
            }
            pos = payloadStart + chunkLen;
        }
        return total;
    }

    public static PreviewData buildPreview(byte[] data, Options options) {
        Result res = fixBytes(data, options);
        if (!res.validMidi) {
            List<PreviewEvent> empty = Collections.emptyList();
            return new PreviewData(res, null, empty, empty, "", "", "", "", 0, 0, 0, 0, null, false);
        }
        TrackSourceInfo fileSrc = detectFileSources(data);
        InputLyricSource resolvedIn = resolveInputSource(options, fileSrc);
        OutputLyricFormat resolvedOut = resolveOutputFormat(options, resolvedIn);
        boolean wbOnlyQ = fileSrc.hasAnyWordBox && !fileSrc.hasValidWordBox;

        Options beforeOpts = options.copy();
        if (resolvedIn != null) {
            beforeOpts.inputSource = resolvedIn;
        }
        List<PreviewEvent> beforeEvents = extractTimedTextEvents(data, beforeOpts);

        byte[] baseAfter = res.modified() ? res.outputBytes : data;
        Options afterOpts = options.copy();
        if (resolvedOut == OutputLyricFormat.WORDBOX) {
            afterOpts.inputSource = InputLyricSource.WORDBOX;
        } else if (isTextOutputFormat(resolvedOut)) {
            afterOpts.inputSource = InputLyricSource.TEXT;
            afterOpts.fixText = true;
        } else if (resolvedOut != null) {
            afterOpts.inputSource = InputLyricSource.LYRIC;
            afterOpts.fixLyric = true;
        }
        List<PreviewEvent> afterEvents = res.modified()
                ? extractTimedTextEvents(res.outputBytes, afterOpts)
                : beforeEvents;

        String beforeText = renderPreviewEvents(beforeEvents, false, false);
        String beforeMarkers = renderPreviewEvents(beforeEvents, true, false);
        String afterText = renderPreviewEvents(afterEvents, false, false);
        String afterMarkers = renderPreviewEvents(afterEvents, true, false);

        int chords = 0;
        for (PreviewEvent ev : afterEvents) {
            if (ev.chord) {
                chords++;
            }
        }

        return new PreviewData(res, baseAfter, beforeEvents, afterEvents,
                beforeText, afterText, beforeMarkers, afterMarkers,
                countLines(beforeText), countLines(afterText), beforeEvents.size(), chords,
                resolvedIn, wbOnlyQ);
    }

    public static PreviewData buildPreviewWithStagedAfter(byte[] originalData, byte[] stagedAfterData, Options options) {
        if (stagedAfterData == null) {
            return buildPreview(originalData, options);
        }
        PreviewData origPrev = buildPreview(originalData, options);
        if (!origPrev.fixResult.validMidi) {
            return origPrev;
        }
        TrackSourceInfo stagedSrc = detectFileSources(stagedAfterData);
        Options afterOpts = options.copy();
        afterOpts.inputSource = InputLyricSource.AUTO;
        InputLyricSource resolvedAfterIn = resolveInputSource(afterOpts, stagedSrc);
        if (resolvedAfterIn != null) {
            afterOpts.inputSource = resolvedAfterIn;
            if (resolvedAfterIn == InputLyricSource.TEXT || resolvedAfterIn == InputLyricSource.SOFT_KARAOKE) {
                afterOpts.fixText = true;
            } else if (resolvedAfterIn != InputLyricSource.WORDBOX) {
                afterOpts.fixLyric = true;
            }
        }
        List<PreviewEvent> afterEvents = extractTimedTextEvents(stagedAfterData, afterOpts);
        String afterText = renderPreviewEvents(afterEvents, false, false);
        String afterMarkers = renderPreviewEvents(afterEvents, true, false);
        int chords = 0;
        for (PreviewEvent ev : afterEvents) {
            if (ev.chord) {
                chords++;
            }
        }
        boolean wbOnlyQ = stagedSrc.hasAnyWordBox && !stagedSrc.hasValidWordBox;
        return new PreviewData(origPrev.fixResult, stagedAfterData, origPrev.beforeEvents, afterEvents,
                origPrev.beforeText, afterText, origPrev.beforeMarkers, afterMarkers,
                origPrev.beforeLines, countLines(afterText), afterEvents.size(), chords,
                resolvedAfterIn != null ? resolvedAfterIn : origPrev.detectedSource, wbOnlyQ);
    }

    public static byte[] encodeEditedText(String text) {
        if (text == null || text.isEmpty()) {
            return new byte[0];
        }
        String normalized = text.replace("\r\n", "\r").replace('\n', '\r');
        CharsetEncoder encoder = MIDI_TEXT_CHARSET.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            ByteBuffer bb = encoder.encode(CharBuffer.wrap(normalized));
            byte[] out = new byte[bb.remaining()];
            bb.get(out);
            return out;
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException(
                    "Il testo contiene caratteri non supportati dalla codifica MIDI ("
                            + MIDI_TEXT_CHARSET.name() + ").", ex);
        }
    }

    public static final class InsertedEvent {
        public final int trackIndex;
        public final long tick;
        public final int metaType;
        public final byte[] payload;
        public final int order;
        public final int afterEventIndex; // >= 0 to anchor right after a specific original event at the same tick

        public InsertedEvent(int trackIndex, long tick, int metaType, byte[] payload, int order) {
            this(trackIndex, tick, metaType, payload, order, -1);
        }

        public InsertedEvent(int trackIndex, long tick, int metaType, byte[] payload, int order, int afterEventIndex) {
            this.trackIndex = trackIndex;
            this.tick = Math.max(0L, tick);
            this.metaType = metaType;
            this.payload = payload != null ? payload : new byte[0];
            this.order = order;
            this.afterEventIndex = afterEventIndex;
        }
    }

    public static byte[] applyEditedEvents(byte[] data, Map<Long, byte[]> payloadOverrides) {
        return applyEditedEvents(data, payloadOverrides, null, null, null);
    }

    public static byte[] applyEditedEvents(byte[] data,
                                           Map<Long, byte[]> payloadOverrides,
                                           Set<Long> removedEventKeys,
                                           List<InsertedEvent> insertedEvents) {
        return applyEditedEvents(data, payloadOverrides, removedEventKeys, insertedEvents, null);
    }

    public static byte[] applyEditedEvents(byte[] data,
                                           Map<Long, byte[]> payloadOverrides,
                                           Set<Long> removedEventKeys,
                                           List<InsertedEvent> insertedEvents,
                                           Map<Long, List<long[]>> wordBoxHighlightsOverride) {
        boolean hasOverrides = payloadOverrides != null && !payloadOverrides.isEmpty();
        boolean hasRemovals = removedEventKeys != null && !removedEventKeys.isEmpty();
        boolean hasInsertions = insertedEvents != null && !insertedEvents.isEmpty();
        boolean hasWbHighlights = wordBoxHighlightsOverride != null && !wordBoxHighlightsOverride.isEmpty();
        if (data == null || data.length < 14
                || (!hasOverrides && !hasRemovals && !hasInsertions && !hasWbHighlights)) {
            return data;
        }
        Map<Long, byte[]> ov = hasOverrides ? payloadOverrides : Collections.<Long, byte[]>emptyMap();
        Set<Long> rem = hasRemovals ? removedEventKeys : Collections.<Long>emptySet();
        List<InsertedEvent> ins = hasInsertions ? insertedEvents : Collections.<InsertedEvent>emptyList();
        Map<Long, List<long[]>> wbHl = hasWbHighlights
                ? wordBoxHighlightsOverride
                : Collections.<Long, List<long[]>>emptyMap();
        if (matchesAscii(data, 0, "RIFF") && data.length >= 20 && matchesAscii(data, 8, "RMID")) {
            return applyEditedRiffMidi(data, ov, rem, ins, wbHl);
        }
        if (matchesAscii(data, 0, "MThd")) {
            return applyEditedSmf(data, ov, rem, ins, wbHl);
        }
        return data;
    }

    private static byte[] applyEditedRiffMidi(byte[] data,
                                              Map<Long, byte[]> payloadOverrides,
                                              Set<Long> removedEventKeys,
                                              List<InsertedEvent> insertedEvents,
                                              Map<Long, List<long[]>> wordBoxHighlightsOverride) {
        long riffSize = readUInt32LE(data, 4);
        int riffEnd = (int) Math.min(data.length, 8L + riffSize);
        ByteArrayOutputStream riffBody = new ByteArrayOutputStream(data.length);
        riffBody.write(data, 8, 4); // "RMID"

        int pos = 12;
        while (pos + 8 <= riffEnd) {
            boolean isData = matchesAscii(data, pos, "data");
            long chunkLenLong = readUInt32LE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > riffEnd) {
                riffBody.write(data, pos, riffEnd - pos);
                pos = riffEnd;
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            int pad = (chunkLen & 1) == 1 && (payloadStart + chunkLen < riffEnd) ? 1 : 0;

            if (isData && chunkLen >= 14 && matchesAscii(data, payloadStart, "MThd")) {
                byte[] inner = Arrays.copyOfRange(data, payloadStart, payloadStart + chunkLen);
                byte[] edited = applyEditedSmf(inner, payloadOverrides, removedEventKeys,
                        insertedEvents, wordBoxHighlightsOverride);
                riffBody.write(data, pos, 4); // "data"
                writeUInt32LE(riffBody, edited.length);
                riffBody.write(edited, 0, edited.length);
                if ((edited.length & 1) == 1) {
                    riffBody.write(0);
                }
            } else {
                riffBody.write(data, pos, 8 + chunkLen + pad);
            }
            pos = payloadStart + chunkLen + pad;
        }
        if (pos < riffEnd) {
            riffBody.write(data, pos, riffEnd - pos);
        }

        byte[] bodyBytes = riffBody.toByteArray();
        ByteArrayOutputStream full = new ByteArrayOutputStream(8 + bodyBytes.length + (data.length - riffEnd));
        full.write(data, 0, 4); // "RIFF"
        writeUInt32LE(full, bodyBytes.length);
        full.write(bodyBytes, 0, bodyBytes.length);
        if (riffEnd < data.length) {
            full.write(data, riffEnd, data.length - riffEnd);
        }
        return full.toByteArray();
    }

    private static byte[] applyEditedSmf(byte[] data,
                                         Map<Long, byte[]> payloadOverrides,
                                         Set<Long> removedEventKeys,
                                         List<InsertedEvent> insertedEvents,
                                         Map<Long, List<long[]>> wordBoxHighlightsOverride) {
        long headerLen = readUInt32BE(data, 4);
        if (headerLen < 6 || 8L + headerLen > data.length) {
            return data;
        }
        int pos = (int) (8L + headerLen);
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        out.write(data, 0, pos);
        int trackIndex = 0;

        while (pos + 8 <= data.length) {
            boolean isMTrk = matchesAscii(data, pos, "MTrk");
            long chunkLenLong = readUInt32BE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > data.length) {
                out.write(data, pos, data.length - pos);
                pos = data.length;
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            if (isMTrk) {
                byte[] rewritten = applyEditedTrack(data, payloadStart, payloadStart + chunkLen,
                        trackIndex, payloadOverrides, removedEventKeys, insertedEvents, wordBoxHighlightsOverride);
                out.write(data, pos, 4); // "MTrk"
                writeUInt32BE(out, rewritten.length);
                out.write(rewritten, 0, rewritten.length);
                trackIndex++;
            } else {
                out.write(data, pos, 8 + chunkLen);
            }
            pos = payloadStart + chunkLen;
        }
        if (pos < data.length) {
            out.write(data, pos, data.length - pos);
        }
        return out.toByteArray();
    }

    private static final class EditTrackEvent {
        long tick;
        byte[] rawBody;
        boolean isMetaEdit;
        int metaType;
        int wbCmd;
        byte[] payload;
        boolean isEndOfTrack;
        int impliedStatus; // non-zero if rawBody starts with a running-status data byte (< 0x80)
        int origEventIndex = -1;
        int insertedAnchorIndex = -1;
        boolean removed;
        boolean hasPairedWbSync;
        boolean isWbSync;
        boolean isWbCcResetOrUnhighlight;
    }

    private static byte[] applyEditedTrack(byte[] data, int start, int end,
                                           int trackIndex,
                                           Map<Long, byte[]> payloadOverrides,
                                           Set<Long> removedEventKeys,
                                           List<InsertedEvent> insertedEvents,
                                           Map<Long, List<long[]>> wordBoxHighlightsOverride) {
        List<InsertedEvent> trackInserts = new ArrayList<InsertedEvent>();
        for (InsertedEvent ie : insertedEvents) {
            if (ie.trackIndex == trackIndex) {
                trackInserts.add(ie);
            }
        }
        Collections.sort(trackInserts, new Comparator<InsertedEvent>() {
            @Override
            public int compare(InsertedEvent a, InsertedEvent b) {
                int c = Long.compare(a.tick, b.tick);
                return c != 0 ? c : Integer.compare(a.order, b.order);
            }
        });

        List<EditTrackEvent> events = new ArrayList<EditTrackEvent>();
        int pos = start;
        int runningStatus = 0;
        int eventIndex = 0;
        long absTick = 0;
        boolean modified = false;
        int unparsedStart = -1;
        boolean trackHasWbSync = false;
        EditTrackEvent lastWbLyric = null;
        Long lastWbLyricKey = null;
        long lastWbLyricTick = -1;
        java.util.ArrayDeque<Long> wbLineQueue = new java.util.ArrayDeque<Long>();
        boolean wbSawSync = false;
        Long activeWbLineKey = null;
        Map<Long, EditTrackEvent> wbAnchorEvent = new HashMap<Long, EditTrackEvent>();
        Set<Long> removedWbLineKeys = new java.util.HashSet<Long>();

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                unparsedStart = eventStart;
                break;
            }
            pos = delta.nextPos;
            if (pos >= end) {
                unparsedStart = eventStart;
                break;
            }
            absTick += delta.value;
            int bodyStart = pos;
            int b = data[pos] & 0xFF;

            EditTrackEvent ev = new EditTrackEvent();
            ev.tick = absTick;
            ev.origEventIndex = eventIndex;

            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    unparsedStart = eventStart;
                    break;
                }
                int metaType = data[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int nextPos = lenRes.nextPos + (int) lenRes.value;
                ev.metaType = metaType;
                ev.isEndOfTrack = (metaType == 0x2F);
                long key = (((long) trackIndex) << 32) | (eventIndex & 0xFFFFFFFFL);
                if ((metaType == META_LYRIC || metaType == META_TEXT) && removedEventKeys.contains(Long.valueOf(key))) {
                    ev.removed = true;
                    modified = true;
                } else {
                    byte[] replacement = payloadOverrides.get(Long.valueOf(key));
                    if (replacement != null && (metaType == META_LYRIC || metaType == META_TEXT)) {
                        ev.isMetaEdit = true;
                        ev.payload = replacement;
                        modified = true;
                    } else {
                        ev.rawBody = Arrays.copyOfRange(data, bodyStart, nextPos);
                    }
                }
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                if (b == 0xF0 && isWordBoxLyricSysEx(data, payloadStart, payloadLen)) {
                    ev.metaType = META_WORDBOX;
                    ev.wbCmd = data[payloadStart + 4] & 0xFF;
                    long key = (((long) trackIndex) << 32) | (eventIndex & 0xFFFFFFFFL);
                    Long keyObj = Long.valueOf(key);
                    byte[] origWbText = extractWordBoxTextBytes(data, payloadStart, payloadLen);
                    boolean origVisible = origWbText.length > 0 && !isOnlyQuestionMarks(origWbText) && hasVisibleText(origWbText);
                    if (origVisible) {
                        wbLineQueue.addLast(keyObj);
                        if (!wbSawSync) {
                            activeWbLineKey = keyObj;
                            wbAnchorEvent.put(keyObj, ev);
                        }
                    }
                    byte[] replacement = payloadOverrides.get(keyObj);
                    if (removedEventKeys.contains(keyObj) || (replacement != null && !hasVisibleText(replacement))) {
                        ev.removed = true;
                        modified = true;
                        if (origVisible) {
                            removedWbLineKeys.add(keyObj);
                        }
                    } else if (replacement != null) {
                        ev.isMetaEdit = true;
                        ev.payload = replacement;
                        modified = true;
                    } else {
                        ev.rawBody = Arrays.copyOfRange(data, bodyStart, nextPos);
                    }
                    lastWbLyric = ev;
                    lastWbLyricKey = keyObj;
                    lastWbLyricTick = absTick;
                } else if (b == 0xF0 && isWordBoxSyncSysEx(data, payloadStart, payloadLen)) {
                    trackHasWbSync = true;
                    wbSawSync = true;
                    ev.isWbSync = true;
                    if (!wbLineQueue.isEmpty()) {
                        activeWbLineKey = wbLineQueue.removeFirst();
                    } else {
                        activeWbLineKey = null;
                    }
                    boolean lineRemoved = (activeWbLineKey != null && removedWbLineKeys.contains(activeWbLineKey));
                    if (lineRemoved) {
                        ev.removed = true;
                        modified = true;
                        if (!events.isEmpty()) {
                            EditTrackEvent prevEv = events.get(events.size() - 1);
                            if (!prevEv.removed && prevEv.tick == absTick && prevEv.isWbCcResetOrUnhighlight
                                    && prevEv.rawBody != null && prevEv.rawBody.length >= 2
                                    && (prevEv.rawBody[prevEv.rawBody.length - 1] & 0xFF) == 0) {
                                prevEv.removed = true;
                            }
                        }
                        lastWbLyric = null;
                        lastWbLyricKey = null;
                    } else if (lastWbLyric != null && absTick == lastWbLyricTick
                            && lastWbLyricKey != null && lastWbLyricKey.equals(activeWbLineKey)) {
                        if (lastWbLyric.removed) {
                            ev.removed = true;
                            modified = true;
                        } else {
                            lastWbLyric.hasPairedWbSync = true;
                            ev.removed = true;
                            if (activeWbLineKey != null) {
                                wbAnchorEvent.put(activeWbLineKey, lastWbLyric);
                            }
                        }
                        lastWbLyric = null;
                        lastWbLyricKey = null;
                    } else {
                        ev.rawBody = Arrays.copyOfRange(data, bodyStart, nextPos);
                        if (activeWbLineKey != null) {
                            wbAnchorEvent.put(activeWbLineKey, ev);
                        }
                        lastWbLyric = null;
                        lastWbLyricKey = null;
                    }
                } else {
                    lastWbLyric = null;
                    lastWbLyricKey = null;
                    ev.rawBody = Arrays.copyOfRange(data, bodyStart, nextPos);
                }
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                lastWbLyric = null;
                lastWbLyricKey = null;
                if (b == 0xB0 && dataBytes == 2 && (data[pos + 1] & 0xFF) == 0x1F) {
                    int val = data[pos + 2] & 0xFF;
                    if (val == 0 || val == 127) {
                        ev.isWbCcResetOrUnhighlight = true;
                        if (val == 127) {
                            activeWbLineKey = null;
                        }
                    } else if (val >= 1 && val <= 126 && activeWbLineKey != null
                            && (wordBoxHighlightsOverride.containsKey(activeWbLineKey)
                                || removedWbLineKeys.contains(activeWbLineKey))) {
                        ev.removed = true;
                        modified = true;
                    }
                }
                ev.rawBody = Arrays.copyOfRange(data, bodyStart, nextPos);
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            } else if (b < 0x80) {
                lastWbLyric = null;
                lastWbLyricKey = null;
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    unparsedStart = eventStart;
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                if (runningStatus == 0xB0 && dataBytes == 2 && (data[pos] & 0xFF) == 0x1F) {
                    int val = data[pos + 1] & 0xFF;
                    if (val == 0 || val == 127) {
                        ev.isWbCcResetOrUnhighlight = true;
                        if (val == 127) {
                            activeWbLineKey = null;
                        }
                    } else if (val >= 1 && val <= 126 && activeWbLineKey != null
                            && (wordBoxHighlightsOverride.containsKey(activeWbLineKey)
                                || removedWbLineKeys.contains(activeWbLineKey))) {
                        ev.removed = true;
                        modified = true;
                    }
                }
                ev.impliedStatus = runningStatus;
                ev.rawBody = Arrays.copyOfRange(data, bodyStart, nextPos);
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                ev.rawBody = Arrays.copyOfRange(data, bodyStart, nextPos);
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            }
        }

        if (!trackInserts.isEmpty()) {
            modified = true;
            long maxTick = events.isEmpty() ? 0L : events.get(events.size() - 1).tick;
            for (InsertedEvent ie : trackInserts) {
                long clampedTick = Math.min(ie.tick, maxTick);
                EditTrackEvent newEv = new EditTrackEvent();
                newEv.tick = clampedTick;
                newEv.isMetaEdit = true;
                newEv.metaType = ie.metaType;
                newEv.payload = ie.payload;
                newEv.insertedAnchorIndex = ie.afterEventIndex;

                int insertAt = -1;
                if (ie.afterEventIndex >= 0) {
                    for (int i = 0; i < events.size(); i++) {
                        EditTrackEvent cur = events.get(i);
                        if (cur.origEventIndex == ie.afterEventIndex && cur.tick == clampedTick) {
                            insertAt = i + 1;
                            while (insertAt < events.size()
                                    && events.get(insertAt).insertedAnchorIndex == ie.afterEventIndex
                                    && events.get(insertAt).tick == clampedTick) {
                                insertAt++;
                            }
                            break;
                        }
                    }
                }
                if (insertAt < 0) {
                    insertAt = events.size();
                    for (int i = 0; i < events.size(); i++) {
                        EditTrackEvent cur = events.get(i);
                        if (cur.isEndOfTrack) {
                            insertAt = i;
                            break;
                        }
                        if (cur.tick > clampedTick) {
                            insertAt = i;
                            break;
                        }
                    }
                }
                if (newEv.metaType == META_WORDBOX && trackHasWbSync) {
                    newEv.hasPairedWbSync = true;
                }
                events.add(insertAt, newEv);
            }
        }

        if (!wordBoxHighlightsOverride.isEmpty()) {
            long maxTick = events.isEmpty() ? 0L : events.get(events.size() - 1).tick;
            for (Map.Entry<Long, List<long[]>> entry : wordBoxHighlightsOverride.entrySet()) {
                long lineKey = entry.getKey().longValue();
                int keyTrack = (int) (lineKey >>> 32);
                if (keyTrack != trackIndex) {
                    continue;
                }
                List<long[]> hlList = entry.getValue();
                if (hlList == null || hlList.isEmpty() || removedWbLineKeys.contains(entry.getKey())) {
                    continue;
                }
                EditTrackEvent anchor = wbAnchorEvent.get(entry.getKey());
                if (anchor == null) {
                    continue;
                }
                int anchorPos = events.indexOf(anchor);
                if (anchorPos < 0) {
                    continue;
                }
                List<long[]> sortedHl = new ArrayList<long[]>(hlList);
                Collections.sort(sortedHl, new Comparator<long[]>() {
                    @Override
                    public int compare(long[] a, long[] b) {
                        return Long.compare(a[0], b[0]);
                    }
                });
                int searchFrom = anchorPos + 1;
                for (long[] pair : sortedHl) {
                    long clampedTick = Math.max(anchor.tick, Math.min(pair[0], maxTick));
                    int endChar = (int) Math.max(1L, Math.min(126L, pair[1]));
                    EditTrackEvent ccEv = new EditTrackEvent();
                    ccEv.tick = clampedTick;
                    ccEv.rawBody = new byte[]{(byte) 0xB0, (byte) 0x1F, (byte) endChar};
                    int insertAt = events.size();
                    for (int i = searchFrom; i < events.size(); i++) {
                        EditTrackEvent cur = events.get(i);
                        if (cur.isEndOfTrack) {
                            insertAt = i;
                            break;
                        }
                        if (cur.tick > clampedTick) {
                            insertAt = i;
                            break;
                        }
                        if (cur.tick == clampedTick && !cur.removed
                                && (cur.isWbSync || cur.isWbCcResetOrUnhighlight)) {
                            insertAt = i;
                            break;
                        }
                    }
                    events.add(insertAt, ccEv);
                    searchFrom = insertAt + 1;
                    modified = true;
                }
            }
        }

        if (!modified) {
            return Arrays.copyOfRange(data, start, end);
        }

        int lastKeptIdx = -1;
        for (int i = events.size() - 1; i >= 0; i--) {
            if (!events.get(i).removed) {
                lastKeptIdx = i;
                break;
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start + trackInserts.size() * 16);
        long prevTick = 0;
        int emittedRunningStatus = 0;
        int wbSlot = 0;

        for (int i = 0; i < events.size(); i++) {
            EditTrackEvent ev = events.get(i);
            if (ev.removed) {
                if (i < lastKeptIdx) {
                    continue;
                }
                long dt = Math.max(0L, ev.tick - prevTick);
                prevTick = ev.tick;
                writeVlq(out, dt);
                out.write(0xFF);
                out.write(ev.metaType == META_WORDBOX ? META_LYRIC : (ev.metaType & 0xFF));
                out.write(0x00);
                emittedRunningStatus = 0;
                continue;
            }
            long dt = Math.max(0L, ev.tick - prevTick);
            prevTick = ev.tick;
            writeVlq(out, dt);
            if (ev.isMetaEdit) {
                if (ev.metaType == META_WORDBOX) {
                    int cmd = (ev.wbCmd >= 0x04 && ev.wbCmd <= 0x07) ? ev.wbCmd : (0x04 + (wbSlot % 4));
                    wbSlot++;
                    writeWordBoxLyricSysEx(out, cmd, ev.payload);
                } else {
                    out.write(0xFF);
                    out.write(ev.metaType);
                    writeVlq(out, ev.payload.length);
                    out.write(ev.payload, 0, ev.payload.length);
                }
                emittedRunningStatus = 0;
            } else {
                if (ev.impliedStatus != 0 && emittedRunningStatus != ev.impliedStatus) {
                    out.write(ev.impliedStatus);
                    emittedRunningStatus = ev.impliedStatus;
                } else if (ev.rawBody.length > 0) {
                    int b0 = ev.rawBody[0] & 0xFF;
                    if (b0 >= 0x80 && b0 <= 0xEF) {
                        emittedRunningStatus = b0;
                    } else if (b0 == 0xF0 || b0 == 0xF7 || (b0 >= 0xF1 && b0 <= 0xF6) || b0 == 0xFF) {
                        emittedRunningStatus = 0;
                    }
                }
                out.write(ev.rawBody, 0, ev.rawBody.length);
            }
            if (ev.hasPairedWbSync) {
                writeVlq(out, 0);
                writeWordBoxSyncSysEx(out);
                emittedRunningStatus = 0;
            }
        }

        if (unparsedStart >= 0 && unparsedStart < end) {
            out.write(data, unparsedStart, end - unparsedStart);
        }
        return out.toByteArray();
    }

    public static boolean isChordEvent(String trackName, int metaType, byte[] payload) {
        return isChordEvent(trackName, metaType, payload, false);
    }

    public static boolean isChordEvent(String trackName, int metaType, byte[] payload, boolean trackHasLyrics) {
        if (trackName != null) {
            String tn = trackName.toLowerCase(Locale.ROOT);
            if (tn.contains("chord") || tn.contains("accord")) {
                return true;
            }
        }
        if (payload == null || payload.length == 0) {
            return false;
        }
        String raw = new String(payload, MIDI_TEXT_CHARSET)
                .replace("\r", "")
                .replace("\n", "")
                .replace("\0", "")
                .trim();
        if (raw.isEmpty()) {
            return false;
        }
        if (raw.startsWith("[") && raw.endsWith("]") && raw.length() >= 3) {
            String inner = raw.substring(1, raw.length() - 1).trim();
            if (isChordSequence(inner, true)) {
                return true;
            }
        }
        if ((metaType == META_TEXT || metaType == META_LYRIC)
                && raw.length() >= 2 && raw.charAt(0) == '%') {
            if (isChordSequence(raw.substring(1).trim(), true)) {
                return true;
            }
        }
        if (metaType == META_TEXT) {
            if (raw.length() >= 2 && (raw.charAt(0) == '^' || raw.charAt(0) == '~' || raw.charAt(0) == '\u00a7')) {
                if (isChordSequence(raw.substring(1).trim(), true)) {
                    return true;
                }
            }
            if (isChordSequence(raw, trackHasLyrics)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isChordSequence(String text, boolean allowAmbiguousSingle) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        if (isSingleChordToken(text)) {
            return allowAmbiguousSingle || !isAmbiguousWord(text);
        }
        String[] segments = text.split("[|,]+");
        int totalCount = 0;
        String singleToken = null;
        for (String seg : segments) {
            List<String> grouped = groupChordTokens(seg);
            for (String tok : grouped) {
                if (tok.equals("-") || tok.equals("/")) {
                    continue;
                }
                if (!isSingleChordToken(tok)) {
                    return false;
                }
                totalCount++;
                singleToken = tok;
            }
        }
        if (totalCount == 0) {
            return false;
        }
        if (totalCount == 1 && !allowAmbiguousSingle && isAmbiguousWord(singleToken)) {
            return false;
        }
        return true;
    }

    private static boolean isSingleChordToken(String tok) {
        if (tok.equalsIgnoreCase("N.C.") || tok.equalsIgnoreCase("NC")
                || tok.equalsIgnoreCase("NoChords") || tok.equalsIgnoreCase("NoChord")) {
            return true;
        }
        return ENGLISH_CHORD.matcher(tok).matches() || ITALIAN_CHORD.matcher(tok).matches();
    }

    private static boolean isAmbiguousWord(String tok) {
        String low = tok.toLowerCase(Locale.ROOT);
        return low.equals("a") || low.equals("e") || low.equals("am")
                || low.equals("do") || low.equals("re")
                || low.equals("mi") || low.equals("fa") || low.equals("sol")
                || low.equals("la") || low.equals("si");
    }

    private static List<PreviewEvent> extractTimedTextEvents(byte[] data, Options options) {
        byte[] smf = unwrapSmfForPreview(data);
        List<PreviewEvent> out = new ArrayList<PreviewEvent>();
        if (smf == null || smf.length < 14 || !matchesAscii(smf, 0, "MThd")) {
            return out;
        }
        long headerLen = readUInt32BE(smf, 4);
        if (headerLen < 6 || 8L + headerLen > smf.length) {
            return out;
        }

        int smfFormat = ((smf[8] & 0xFF) << 8) | (smf[9] & 0xFF);
        int pos = (int) (8L + headerLen);
        int trackIndex = 0;
        int seq = 0;

        while (pos + 8 <= smf.length) {
            boolean isMTrk = matchesAscii(smf, pos, "MTrk");
            long chunkLenLong = readUInt32BE(smf, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > smf.length) {
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            if (isMTrk) {
                seq = collectTrackTextEvents(smf, payloadStart, payloadStart + chunkLen,
                        trackIndex, seq, options, out);
                trackIndex++;
            }
            pos = payloadStart + chunkLen;
        }

        if (smfFormat != 2) {
            Collections.sort(out, new Comparator<PreviewEvent>() {
                @Override
                public int compare(PreviewEvent a, PreviewEvent b) {
                    if (a.tick != b.tick) {
                        return a.tick < b.tick ? -1 : 1;
                    }
                    if (a.trackIndex != b.trackIndex) {
                        return a.trackIndex < b.trackIndex ? -1 : 1;
                    }
                    return Integer.compare(a.seq, b.seq);
                }
            });
        }
        return out;
    }

    private static byte[] unwrapSmfForPreview(byte[] data) {
        if (data == null || data.length < 14) {
            return null;
        }
        if (matchesAscii(data, 0, "MThd")) {
            return data;
        }
        if (matchesAscii(data, 0, "RIFF") && data.length >= 20 && matchesAscii(data, 8, "RMID")) {
            long riffSize = readUInt32LE(data, 4);
            int riffEnd = (int) Math.min(data.length, 8L + riffSize);
            int pos = 12;
            while (pos + 8 <= riffEnd) {
                boolean isData = matchesAscii(data, pos, "data");
                long chunkLenLong = readUInt32LE(data, pos + 4);
                if (chunkLenLong < 0 || pos + 8L + chunkLenLong > riffEnd) {
                    break;
                }
                int chunkLen = (int) chunkLenLong;
                int payloadStart = pos + 8;
                if (isData && chunkLen >= 14 && matchesAscii(data, payloadStart, "MThd")) {
                    return Arrays.copyOfRange(data, payloadStart, payloadStart + chunkLen);
                }
                int pad = (chunkLen & 1) == 1 && (payloadStart + chunkLen < riffEnd) ? 1 : 0;
                pos = payloadStart + chunkLen + pad;
            }
        }
        return null;
    }

    private static int collectTrackTextEvents(byte[] data, int start, int end,
                                              int trackIndex, int seq, Options options,
                                              List<PreviewEvent> out) {
        int startOutIdx = out.size();
        TrackSourceInfo trackSrc = detectTrackSources(data, start, end);
        InputLyricSource resolvedIn = resolveInputSource(options, trackSrc);
        int pos = start;
        int runningStatus = 0;
        long tick = 0;
        int eventIndex = 0;
        String trackName = null;
        boolean trackHasLyrics = false;
        boolean isWordBoxPreview = (baseInputChannel(resolvedIn) == InputLyricSource.WORDBOX);
        java.util.ArrayDeque<Integer> wbPreviewQueue = isWordBoxPreview ? new java.util.ArrayDeque<Integer>() : null;
        Map<Integer, List<long[]>> wbPreviewHighlights = isWordBoxPreview ? new LinkedHashMap<Integer, List<long[]>>() : null;
        Integer activeWbPreviewIdx = null;
        boolean wbPreviewSawSync = false;

        while (pos < end) {
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                break;
            }
            tick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                break;
            }

            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    break;
                }
                int metaType = data[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;
                if (metaType == 0x03 && trackName == null) {
                    trackName = new String(data, payloadStart, nextPos - payloadStart, MIDI_TEXT_CHARSET).trim();
                }
                if (metaType == META_LYRIC && hasVisibleText(Arrays.copyOfRange(data, payloadStart, nextPos))) {
                    trackHasLyrics = true;
                }
                boolean isTarget = (metaType == META_LYRIC && options.fixLyric)
                        || (metaType == META_TEXT && options.fixText);
                if (isTarget) {
                    byte[] payload = Arrays.copyOfRange(data, payloadStart, nextPos);
                    InputLyricSource baseIn = baseInputChannel(resolvedIn);
                    boolean textIsPureChords = (baseIn == InputLyricSource.LYRIC && !trackSrc.hasText && metaType == META_TEXT);
                    boolean chord = isChordEvent(trackName, metaType, payload, textIsPureChords);
                    boolean include = chord
                            || (metaType == META_LYRIC && baseIn == InputLyricSource.LYRIC)
                            || (metaType == META_TEXT && baseIn == InputLyricSource.TEXT);
                    if (include) {
                        out.add(new PreviewEvent(tick, trackIndex, eventIndex, seq++, metaType, chord, payload));
                    }
                }
                pos = nextPos;
                eventIndex++;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                if (b == 0xF0 && isWordBoxPreview
                        && isWordBoxLyricSysEx(data, payloadStart, payloadLen)) {
                    byte[] wbText = extractWordBoxTextBytes(data, payloadStart, payloadLen);
                    if (wbText.length > 0 && !isOnlyQuestionMarks(wbText)) {
                        int addedIdx = out.size();
                        out.add(new PreviewEvent(tick, trackIndex, eventIndex, seq++, META_WORDBOX, false, wbText));
                        if (hasVisibleText(wbText)) {
                            wbPreviewQueue.addLast(Integer.valueOf(addedIdx));
                            if (!wbPreviewSawSync) {
                                activeWbPreviewIdx = Integer.valueOf(addedIdx);
                            }
                        }
                    }
                } else if (b == 0xF0 && isWordBoxPreview
                        && isWordBoxSyncSysEx(data, payloadStart, payloadLen)) {
                    wbPreviewSawSync = true;
                    if (!wbPreviewQueue.isEmpty()) {
                        activeWbPreviewIdx = wbPreviewQueue.removeFirst();
                    } else {
                        activeWbPreviewIdx = null;
                    }
                } else if (b == 0xF0 && isWordBoxChordSysEx(data, payloadStart, payloadLen)) {
                    byte[] wbChord = extractWordBoxTextBytes(data, payloadStart, payloadLen);
                    if (wbChord.length > 0) {
                        out.add(new PreviewEvent(tick, trackIndex, eventIndex, seq++, META_WORDBOX, true, wbChord));
                    }
                }
                pos = payloadStart + payloadLen;
                eventIndex++;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                if (isWordBoxPreview && b == 0xB0 && dataBytes == 2 && (data[pos + 1] & 0xFF) == 0x1F) {
                    int val = data[pos + 2] & 0xFF;
                    if (val == 127) {
                        activeWbPreviewIdx = null;
                    } else if (val >= 1 && val <= 126 && activeWbPreviewIdx != null) {
                        List<long[]> hl = wbPreviewHighlights.get(activeWbPreviewIdx);
                        if (hl == null) {
                            hl = new ArrayList<long[]>();
                            wbPreviewHighlights.put(activeWbPreviewIdx, hl);
                        }
                        hl.add(new long[]{tick, val});
                    }
                }
                pos += 1 + dataBytes;
                eventIndex++;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                if (pos + dataBytes > end) {
                    break;
                }
                if (isWordBoxPreview && runningStatus == 0xB0 && dataBytes == 2 && (data[pos] & 0xFF) == 0x1F) {
                    int val = data[pos + 1] & 0xFF;
                    if (val == 127) {
                        activeWbPreviewIdx = null;
                    } else if (val >= 1 && val <= 126 && activeWbPreviewIdx != null) {
                        List<long[]> hl = wbPreviewHighlights.get(activeWbPreviewIdx);
                        if (hl == null) {
                            hl = new ArrayList<long[]>();
                            wbPreviewHighlights.put(activeWbPreviewIdx, hl);
                        }
                        hl.add(new long[]{tick, val});
                    }
                }
                pos += dataBytes;
                eventIndex++;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                pos += 1 + dataBytes;
                eventIndex++;
            }
        }
        if (trackHasLyrics) {
            int unambiguousTextChords = 0;
            int nonChordTextEvents = 0;
            for (int i = startOutIdx; i < out.size(); i++) {
                PreviewEvent pe = out.get(i);
                if (pe.metaType == META_TEXT && hasVisibleText(pe.payload)) {
                    if (pe.chord) {
                        unambiguousTextChords++;
                    } else if (!isChordEvent(trackName, pe.metaType, pe.payload, true)) {
                        nonChordTextEvents++;
                    }
                }
            }
            if (unambiguousTextChords >= 4 && nonChordTextEvents == 0) {
                for (int i = startOutIdx; i < out.size(); i++) {
                    PreviewEvent pe = out.get(i);
                    if (!pe.chord && pe.metaType == META_TEXT
                            && isChordEvent(trackName, pe.metaType, pe.payload, true)) {
                        out.set(i, new PreviewEvent(pe.tick, pe.trackIndex, pe.eventIndex, pe.seq,
                                pe.metaType, true, pe.payload));
                    }
                }
            }
        }
        if (isWordBoxPreview && !wbPreviewHighlights.isEmpty()) {
            List<PreviewEvent> rebuilt = new ArrayList<PreviewEvent>(out.size() + wbPreviewHighlights.size() * 4);
            for (int i = 0; i < startOutIdx; i++) {
                rebuilt.add(out.get(i));
            }
            for (int i = startOutIdx; i < out.size(); i++) {
                PreviewEvent pe = out.get(i);
                List<long[]> hl = wbPreviewHighlights.get(Integer.valueOf(i));
                if (hl == null || hl.isEmpty()) {
                    rebuilt.add(pe);
                    continue;
                }
                byte[] full = pe.payload;
                int visLen = full.length;
                while (visLen > 0 && isNewline(full[visLen - 1])) {
                    visLen--;
                }
                if (visLen == 0) {
                    rebuilt.add(pe);
                    continue;
                }
                boolean hasTrailingNl = (visLen < full.length);
                int consumed = 0;
                for (int h = 0; h < hl.size(); h++) {
                    long sylTick = hl.get(h)[0];
                    int targetEnd = Math.min((int) hl.get(h)[1], visLen);
                    if (h == hl.size() - 1 && targetEnd < visLen) {
                        targetEnd = visLen;
                    }
                    if (targetEnd <= consumed) {
                        continue;
                    }
                    boolean isLast = (targetEnd >= visLen);
                    int extra = (isLast && hasTrailingNl) ? 1 : 0;
                    ByteArrayOutputStream np = new ByteArrayOutputStream((targetEnd - consumed) + extra);
                    np.write(full, consumed, targetEnd - consumed);
                    if (extra > 0) {
                        np.write(CR);
                    }
                    rebuilt.add(new PreviewEvent(sylTick, pe.trackIndex, pe.eventIndex, seq++,
                            pe.metaType, false, np.toByteArray()));
                    consumed = targetEnd;
                }
                if (consumed == 0) {
                    rebuilt.add(pe);
                }
            }
            out.clear();
            out.addAll(rebuilt);
        }
        return seq;
    }

    public static String renderEventPayload(byte[] payload, boolean showMarkers) {
        return renderEventPayload(payload, showMarkers, false);
    }

    public static String renderEventPayload(byte[] payload, boolean showMarkers, boolean interpretSlashBreaks) {
        StringBuilder sb = new StringBuilder();
        ByteArrayOutputStream chunk = new ByteArrayOutputStream();
        boolean[] slashMarks = interpretSlashBreaks ? findKaraokeSlashNewlines(payload) : null;
        for (int i = 0; i < payload.length; i++) {
            byte b = payload[i];
            if (b == CR || b == LF) {
                if (chunk.size() > 0) {
                    sb.append(new String(chunk.toByteArray(), MIDI_TEXT_CHARSET));
                    chunk.reset();
                }
                if (showMarkers) {
                    sb.append(b == CR ? "[0D]" : "[0A]");
                }
                sb.append('\n');
            } else if (slashMarks != null && slashMarks[i]) {
                if (chunk.size() > 0) {
                    sb.append(new String(chunk.toByteArray(), MIDI_TEXT_CHARSET));
                    chunk.reset();
                }
                if (showMarkers) {
                    sb.append(b == '/' ? "[/]" : (b == '<' ? "[<]" : "[\\]"));
                }
                sb.append('\n');
            } else if (b != 0x00) {
                chunk.write(b);
            }
        }
        if (chunk.size() > 0) {
            sb.append(new String(chunk.toByteArray(), MIDI_TEXT_CHARSET));
        }
        return sb.toString();
    }

    public static String renderPreviewEvents(List<PreviewEvent> events, boolean showMarkers, boolean showChords) {
        StringBuilder sb = new StringBuilder();
        for (PreviewEvent ev : events) {
            if (!showChords && ev.chord) {
                continue;
            }
            boolean interpretSlash = !ev.chord && !isSoftKaraokeMetadata(ev.metaType, ev.payload);
            sb.append(renderEventPayload(ev.payload, showMarkers, interpretSlash));
        }
        return sb.toString();
    }

    public static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines++;
            }
        }
        return lines;
    }

    private static void writeUInt32LE(ByteArrayOutputStream out, long v) {
        out.write((int) (v & 0xFF));
        out.write((int) ((v >>> 8) & 0xFF));
        out.write((int) ((v >>> 16) & 0xFF));
        out.write((int) ((v >>> 24) & 0xFF));
    }

    // --- Advanced Syllable-to-Note Editor APIs ---

    public static final class MidiNote {
        public final int trackIndex;
        public final int channel;
        public final int pitch;
        public final int velocity;
        public final long startTick;
        public final long endTick;

        public MidiNote(int trackIndex, int channel, int pitch, int velocity, long startTick, long endTick) {
            this.trackIndex = trackIndex;
            this.channel = channel;
            this.pitch = pitch;
            this.velocity = velocity;
            this.startTick = startTick;
            this.endTick = endTick;
        }
    }

    public static final class MidiTimingInfo {
        public final int ppqn;
        public final long totalTicks;
        public final List<MidiNote> notes;
        public final int[] channelNoteCounts;

        public MidiTimingInfo(int ppqn, long totalTicks, List<MidiNote> notes, int[] channelNoteCounts) {
            this.ppqn = ppqn;
            this.totalTicks = totalTicks;
            this.notes = notes;
            this.channelNoteCounts = channelNoteCounts;
        }
    }

    public static final class SyllableMove {
        public final int trackIndex;
        public final int eventIndex;
        public final long newTick;
        public final byte[] newPayload;

        public SyllableMove(int trackIndex, int eventIndex, long newTick, byte[] newPayload) {
            this.trackIndex = trackIndex;
            this.eventIndex = eventIndex;
            this.newTick = newTick;
            this.newPayload = newPayload;
        }
    }

    public static MidiTimingInfo extractMidiNotes(byte[] data) {
        byte[] smf = unwrapSmfForPreview(data);
        List<MidiNote> notes = new ArrayList<MidiNote>();
        int[] counts = new int[16];
        if (smf == null || smf.length < 14 || !matchesAscii(smf, 0, "MThd")) {
            return new MidiTimingInfo(480, 0L, notes, counts);
        }
        long headerLen = readUInt32BE(smf, 4);
        if (headerLen < 6 || 8L + headerLen > smf.length) {
            return new MidiTimingInfo(480, 0L, notes, counts);
        }
        int division = ((smf[12] & 0xFF) << 8) | (smf[13] & 0xFF);
        int ppqn = ((division & 0x8000) == 0 && division > 0) ? division : 480;
        long maxTick = 0;

        int pos = (int) (8L + headerLen);
        int trackIndex = 0;
        while (pos + 8 <= smf.length) {
            boolean isMTrk = matchesAscii(smf, pos, "MTrk");
            long chunkLenLong = readUInt32BE(smf, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > smf.length) {
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            if (isMTrk) {
                long tEnd = collectTrackNotes(smf, payloadStart, payloadStart + chunkLen, trackIndex, notes, counts);
                if (tEnd > maxTick) {
                    maxTick = tEnd;
                }
                trackIndex++;
            }
            pos = payloadStart + chunkLen;
        }

        Collections.sort(notes, new Comparator<MidiNote>() {
            @Override
            public int compare(MidiNote a, MidiNote b) {
                if (a.startTick != b.startTick) {
                    return a.startTick < b.startTick ? -1 : 1;
                }
                if (a.channel != b.channel) {
                    return Integer.compare(a.channel, b.channel);
                }
                return Integer.compare(a.pitch, b.pitch);
            }
        });
        return new MidiTimingInfo(ppqn, maxTick, notes, counts);
    }

    private static long collectTrackNotes(byte[] data, int start, int end, int trackIndex,
                                          List<MidiNote> out, int[] counts) {
        long[][] openStart = new long[16][128];
        int[][] openVel = new int[16][128];
        for (int c = 0; c < 16; c++) {
            Arrays.fill(openStart[c], -1L);
        }

        int pos = start;
        int runningStatus = 0;
        long tick = 0;

        while (pos < end) {
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                break;
            }
            tick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                break;
            }

            int b = data[pos] & 0xFF;
            int status;
            int dataPos;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    break;
                }
                int metaType = data[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                pos = lenRes.nextPos + (int) lenRes.value;
                if (metaType == 0x2F) {
                    break;
                }
                continue;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                pos = lenRes.nextPos + (int) lenRes.value;
                continue;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                status = b;
                dataPos = pos + 1;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                if (dataPos + dataBytes > end) {
                    break;
                }
                pos = dataPos + dataBytes;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    break;
                }
                status = runningStatus;
                dataPos = pos;
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                if (dataPos + dataBytes > end) {
                    break;
                }
                pos = dataPos + dataBytes;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                pos += 1 + dataBytes;
                continue;
            }

            int cmd = status & 0xF0;
            int ch = status & 0x0F;
            if (cmd == 0x90) {
                int pitch = data[dataPos] & 0x7F;
                int vel = data[dataPos + 1] & 0x7F;
                if (vel > 0) {
                    if (openStart[ch][pitch] >= 0) {
                        out.add(new MidiNote(trackIndex, ch, pitch, openVel[ch][pitch],
                                openStart[ch][pitch], Math.max(openStart[ch][pitch] + 1, tick)));
                        counts[ch]++;
                    }
                    openStart[ch][pitch] = tick;
                    openVel[ch][pitch] = vel;
                } else if (openStart[ch][pitch] >= 0) {
                    out.add(new MidiNote(trackIndex, ch, pitch, openVel[ch][pitch],
                            openStart[ch][pitch], Math.max(openStart[ch][pitch] + 1, tick)));
                    counts[ch]++;
                    openStart[ch][pitch] = -1L;
                }
            } else if (cmd == 0x80) {
                int pitch = data[dataPos] & 0x7F;
                if (openStart[ch][pitch] >= 0) {
                    out.add(new MidiNote(trackIndex, ch, pitch, openVel[ch][pitch],
                            openStart[ch][pitch], Math.max(openStart[ch][pitch] + 1, tick)));
                    counts[ch]++;
                    openStart[ch][pitch] = -1L;
                }
            }
        }

        for (int c = 0; c < 16; c++) {
            for (int p = 0; p < 128; p++) {
                if (openStart[c][p] >= 0) {
                    out.add(new MidiNote(trackIndex, c, p, openVel[c][p],
                            openStart[c][p], Math.max(openStart[c][p] + 1, tick)));
                    counts[c]++;
                }
            }
        }
        return tick;
    }

    public static final class SyllableSpec {
        public final int trackIndex;
        public final long tick;
        public final int metaType;
        public final byte[] payload;

        public SyllableSpec(long tick, int metaType, byte[] payload) {
            this(-1, tick, metaType, payload);
        }

        public SyllableSpec(int trackIndex, long tick, int metaType, byte[] payload) {
            this.trackIndex = trackIndex;
            this.tick = Math.max(0L, tick);
            this.metaType = metaType;
            this.payload = (payload != null) ? payload : new byte[0];
        }
    }

    public static byte[] applySyllableRetiming(byte[] data, List<SyllableMove> moves) {
        if (data == null || moves == null || moves.isEmpty()) {
            return data;
        }
        return rewriteTrackSyllables(data, moves, null, -1, null);
    }

    public static byte[] replaceSyllables(byte[] data, Set<Long> removeEventKeys,
                                          int targetTrackIndex, List<SyllableSpec> newSyllables) {
        return applySyllableEdits(data, Collections.<SyllableMove>emptyList(),
                removeEventKeys, targetTrackIndex, newSyllables);
    }

    public static byte[] applySyllableEdits(byte[] data, List<SyllableMove> moves,
                                            Set<Long> removeEventKeys, int targetTrackIndex,
                                            List<SyllableSpec> insertions) {
        if (data == null) {
            return null;
        }
        boolean hasMoves = (moves != null && !moves.isEmpty());
        boolean hasRemovals = (removeEventKeys != null && !removeEventKeys.isEmpty());
        boolean hasInsertions = (insertions != null && !insertions.isEmpty() && targetTrackIndex >= 0);
        if (!hasMoves && !hasRemovals && !hasInsertions) {
            return data;
        }
        return rewriteTrackSyllables(data,
                hasMoves ? moves : Collections.<SyllableMove>emptyList(),
                removeEventKeys, targetTrackIndex, insertions);
    }

    private static byte[] rewriteTrackSyllables(byte[] data, List<SyllableMove> moves,
                                                Set<Long> removeEventKeys, int insertTrackIndex,
                                                List<SyllableSpec> insertions) {
        if (matchesAscii(data, 0, "RIFF") && data.length >= 20 && matchesAscii(data, 8, "RMID")) {
            return applyRetimingToRiff(data, moves, removeEventKeys, insertTrackIndex, insertions);
        }
        if (matchesAscii(data, 0, "MThd")) {
            return applyRetimingToSmf(data, moves, removeEventKeys, insertTrackIndex, insertions);
        }
        return data;
    }

    private static byte[] applyRetimingToRiff(byte[] data, List<SyllableMove> moves,
                                              Set<Long> removeEventKeys, int insertTrackIndex,
                                              List<SyllableSpec> insertions) {
        long riffSize = readUInt32LE(data, 4);
        int riffEnd = (int) Math.min(data.length, 8L + riffSize);
        if (riffEnd < 12) {
            return data;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream(data.length);
        body.write('R');
        body.write('M');
        body.write('I');
        body.write('D');
        int pos = 12;
        while (pos + 8 <= riffEnd) {
            boolean isData = matchesAscii(data, pos, "data");
            long chunkLenLong = readUInt32LE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > riffEnd) {
                body.write(data, pos, riffEnd - pos);
                pos = riffEnd;
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            int pad = (chunkLen & 1) == 1 && (payloadStart + chunkLen < riffEnd) ? 1 : 0;
            if (isData && chunkLen >= 14 && matchesAscii(data, payloadStart, "MThd")) {
                byte[] smf = Arrays.copyOfRange(data, payloadStart, payloadStart + chunkLen);
                byte[] outSmf = applyRetimingToSmf(smf, moves, removeEventKeys, insertTrackIndex, insertions);
                body.write(data, pos, 4);
                writeUInt32LE(body, outSmf.length);
                body.write(outSmf, 0, outSmf.length);
                if ((outSmf.length & 1) == 1) {
                    body.write(0);
                }
            } else {
                body.write(data, pos, 8 + chunkLen + pad);
            }
            pos = payloadStart + chunkLen + pad;
        }
        if (pos < riffEnd) {
            body.write(data, pos, riffEnd - pos);
        }
        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + bodyBytes.length + (data.length - riffEnd));
        out.write('R');
        out.write('I');
        out.write('F');
        out.write('F');
        writeUInt32LE(out, bodyBytes.length);
        out.write(bodyBytes, 0, bodyBytes.length);
        if (riffEnd < data.length) {
            out.write(data, riffEnd, data.length - riffEnd);
        }
        return out.toByteArray();
    }

    private static byte[] applyRetimingToSmf(byte[] data, List<SyllableMove> moves,
                                             Set<Long> removeEventKeys, int insertTrackIndex,
                                             List<SyllableSpec> insertions) {
        long headerLen = readUInt32BE(data, 4);
        if (headerLen < 6 || 8L + headerLen > data.length) {
            return data;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        int pos = (int) (8L + headerLen);
        out.write(data, 0, pos);
        int trackIndex = 0;

        while (pos + 8 <= data.length) {
            boolean isMTrk = matchesAscii(data, pos, "MTrk");
            long chunkLenLong = readUInt32BE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > data.length) {
                out.write(data, pos, data.length - pos);
                pos = data.length;
                break;
            }
            int chunkLen = (int) chunkLenLong;
            int payloadStart = pos + 8;
            if (isMTrk) {
                byte[] newTrack = retimeTrack(data, payloadStart, payloadStart + chunkLen, trackIndex,
                        moves, removeEventKeys, insertTrackIndex, insertions);
                out.write('M');
                out.write('T');
                out.write('r');
                out.write('k');
                writeUInt32BE(out, newTrack.length);
                out.write(newTrack, 0, newTrack.length);
                trackIndex++;
            } else {
                out.write(data, pos, 8 + chunkLen);
            }
            pos = payloadStart + chunkLen;
        }
        if (pos < data.length) {
            out.write(data, pos, data.length - pos);
        }
        return out.toByteArray();
    }

    private static byte[] retimeTrack(byte[] data, int start, int end, int trackIndex,
                                      List<SyllableMove> moves, Set<Long> removeEventKeys,
                                      int insertTrackIndex, List<SyllableSpec> insertions) {
        Map<Integer, SyllableMove> moveMap = new java.util.HashMap<Integer, SyllableMove>();
        if (moves != null) {
            for (int i = 0; i < moves.size(); i++) {
                SyllableMove m = moves.get(i);
                if (m.trackIndex == trackIndex) {
                    moveMap.put(Integer.valueOf(m.eventIndex), m);
                }
            }
        }
        boolean hasRemovalsForTrack = false;
        if (removeEventKeys != null && !removeEventKeys.isEmpty()) {
            for (Long key : removeEventKeys) {
                if ((int) (key.longValue() >>> 32) == trackIndex) {
                    hasRemovalsForTrack = true;
                    break;
                }
            }
        }
        List<SyllableSpec> trackInsertions = new ArrayList<SyllableSpec>();
        if (insertions != null) {
            for (int i = 0; i < insertions.size(); i++) {
                SyllableSpec spec = insertions.get(i);
                int targetTrk = (spec.trackIndex >= 0) ? spec.trackIndex : insertTrackIndex;
                if (targetTrk == trackIndex) {
                    trackInsertions.add(spec);
                }
            }
        }
        boolean hasInsertionsForTrack = !trackInsertions.isEmpty();
        if (moveMap.isEmpty() && !hasRemovalsForTrack && !hasInsertionsForTrack) {
            return Arrays.copyOfRange(data, start, end);
        }

        List<EditTrackEvent> events = new ArrayList<EditTrackEvent>();
        EditTrackEvent eotEvent = null;
        int pos = start;
        int runningStatus = 0;
        long tick = 0;
        int eventIndex = 0;
        int unparsedStart = -1;
        boolean modified = false;
        boolean trackHasWbSync = false;
        EditTrackEvent lastWbLyric = null;
        long lastWbLyricOrigTick = -1;
        boolean lastWbLyricRemoved = false;

        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                unparsedStart = eventStart;
                break;
            }
            tick += delta.value;
            pos = delta.nextPos;
            if (pos >= end) {
                unparsedStart = eventStart;
                break;
            }

            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    unparsedStart = eventStart;
                    break;
                }
                int metaType = data[pos + 1] & 0xFF;
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int nextPos = payloadStart + (int) lenRes.value;

                EditTrackEvent ev = new EditTrackEvent();
                ev.tick = tick;
                ev.origEventIndex = eventIndex;
                ev.metaType = metaType;
                ev.isEndOfTrack = (metaType == 0x2F);
                long evKey = (((long) trackIndex) << 32) | (eventIndex & 0xFFFFFFFFL);
                if (!ev.isEndOfTrack && removeEventKeys != null && removeEventKeys.contains(Long.valueOf(evKey))) {
                    modified = true;
                    pos = nextPos;
                    eventIndex++;
                    continue;
                }
                SyllableMove mv = moveMap.get(Integer.valueOf(eventIndex));
                if (mv != null && !ev.isEndOfTrack) {
                    long nt = Math.max(0L, mv.newTick);
                    if (nt != ev.tick) {
                        ev.tick = nt;
                        modified = true;
                    }
                    if (mv.newPayload != null) {
                        ev.isMetaEdit = true;
                        ev.payload = mv.newPayload;
                        modified = true;
                    } else {
                        ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                    }
                } else {
                    ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                }
                if (ev.isEndOfTrack && eotEvent == null) {
                    eotEvent = ev;
                } else {
                    events.add(ev);
                }
                pos = nextPos;
                eventIndex++;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    unparsedStart = eventStart;
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                if (b == 0xF0 && isWordBoxLyricSysEx(data, payloadStart, payloadLen)) {
                    long evKey = (((long) trackIndex) << 32) | (eventIndex & 0xFFFFFFFFL);
                    if (removeEventKeys != null && removeEventKeys.contains(Long.valueOf(evKey))) {
                        modified = true;
                        lastWbLyric = null;
                        lastWbLyricOrigTick = tick;
                        lastWbLyricRemoved = true;
                        pos = nextPos;
                        eventIndex++;
                        continue;
                    }
                    EditTrackEvent ev = new EditTrackEvent();
                    ev.tick = tick;
                    ev.origEventIndex = eventIndex;
                    ev.metaType = META_WORDBOX;
                    ev.wbCmd = data[payloadStart + 4] & 0xFF;
                    SyllableMove mv = moveMap.get(Integer.valueOf(eventIndex));
                    if (mv != null) {
                        long nt = Math.max(0L, mv.newTick);
                        if (nt != ev.tick) {
                            ev.tick = nt;
                            modified = true;
                        }
                        if (mv.newPayload != null) {
                            ev.isMetaEdit = true;
                            ev.payload = mv.newPayload;
                            modified = true;
                        } else {
                            ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                        }
                    } else {
                        ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                    }
                    events.add(ev);
                    lastWbLyric = ev;
                    lastWbLyricOrigTick = tick;
                    lastWbLyricRemoved = false;
                } else if (b == 0xF0 && isWordBoxSyncSysEx(data, payloadStart, payloadLen)) {
                    trackHasWbSync = true;
                    if (tick == lastWbLyricOrigTick && (lastWbLyricRemoved || lastWbLyric != null)) {
                        if (!lastWbLyricRemoved && lastWbLyric != null) {
                            lastWbLyric.hasPairedWbSync = true;
                        }
                        lastWbLyric = null;
                        lastWbLyricRemoved = false;
                        lastWbLyricOrigTick = -1;
                    } else {
                        EditTrackEvent ev = new EditTrackEvent();
                        ev.tick = tick;
                        ev.origEventIndex = eventIndex;
                        ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                        events.add(ev);
                    }
                } else {
                    EditTrackEvent ev = new EditTrackEvent();
                    ev.tick = tick;
                    ev.origEventIndex = eventIndex;
                    ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                    events.add(ev);
                }
                pos = nextPos;
                eventIndex++;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                EditTrackEvent ev = new EditTrackEvent();
                ev.tick = tick;
                ev.origEventIndex = eventIndex;
                ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    unparsedStart = eventStart;
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                EditTrackEvent ev = new EditTrackEvent();
                ev.tick = tick;
                ev.origEventIndex = eventIndex;
                ev.impliedStatus = runningStatus;
                ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    unparsedStart = eventStart;
                    break;
                }
                EditTrackEvent ev = new EditTrackEvent();
                ev.tick = tick;
                ev.origEventIndex = eventIndex;
                ev.rawBody = Arrays.copyOfRange(data, pos, nextPos);
                events.add(ev);
                pos = nextPos;
                eventIndex++;
            }
        }

        if (hasInsertionsForTrack) {
            for (int i = 0; i < trackInsertions.size(); i++) {
                SyllableSpec spec = trackInsertions.get(i);
                EditTrackEvent ins = new EditTrackEvent();
                ins.tick = spec.tick;
                ins.origEventIndex = eventIndex + i;
                ins.metaType = spec.metaType;
                ins.isMetaEdit = true;
                ins.payload = spec.payload;
                if (ins.metaType == META_WORDBOX && trackHasWbSync) {
                    ins.hasPairedWbSync = true;
                }
                events.add(ins);
            }
            modified = true;
        }

        if (!modified) {
            return Arrays.copyOfRange(data, start, end);
        }

        Collections.sort(events, new Comparator<EditTrackEvent>() {
            @Override
            public int compare(EditTrackEvent a, EditTrackEvent b) {
                if (a.tick != b.tick) {
                    return a.tick < b.tick ? -1 : 1;
                }
                return Integer.compare(a.origEventIndex, b.origEventIndex);
            }
        });

        long maxTick = 0;
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).tick > maxTick) {
                maxTick = events.get(i).tick;
            }
        }
        if (eotEvent != null) {
            if (maxTick > eotEvent.tick) {
                eotEvent.tick = maxTick;
            }
            events.add(eotEvent);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start + 32);
        long prevTick = 0;
        int emittedRunningStatus = 0;
        int wbSlot = 0;
        for (int i = 0; i < events.size(); i++) {
            EditTrackEvent ev = events.get(i);
            long dt = Math.max(0L, ev.tick - prevTick);
            prevTick = ev.tick;
            writeVlq(out, dt);
            if (ev.isMetaEdit) {
                if (ev.metaType == META_WORDBOX) {
                    int cmd = (ev.wbCmd >= 0x04 && ev.wbCmd <= 0x07) ? ev.wbCmd : (0x04 + (wbSlot % 4));
                    wbSlot++;
                    writeWordBoxLyricSysEx(out, cmd, ev.payload);
                } else {
                    out.write(0xFF);
                    out.write(ev.metaType);
                    writeVlq(out, ev.payload.length);
                    out.write(ev.payload, 0, ev.payload.length);
                }
                emittedRunningStatus = 0;
            } else {
                if (ev.impliedStatus != 0 && emittedRunningStatus != ev.impliedStatus) {
                    out.write(ev.impliedStatus);
                    emittedRunningStatus = ev.impliedStatus;
                } else if (ev.rawBody.length > 0) {
                    int b0 = ev.rawBody[0] & 0xFF;
                    if (b0 >= 0x80 && b0 <= 0xEF) {
                        emittedRunningStatus = b0;
                    } else if (b0 == 0xF0 || b0 == 0xF7 || (b0 >= 0xF1 && b0 <= 0xF6) || b0 == 0xFF) {
                        emittedRunningStatus = 0;
                    }
                }
                out.write(ev.rawBody, 0, ev.rawBody.length);
            }
            if (ev.hasPairedWbSync) {
                writeVlq(out, 0);
                writeWordBoxSyncSysEx(out);
                emittedRunningStatus = 0;
            }
        }
        if (unparsedStart >= 0 && unparsedStart < end) {
            out.write(data, unparsedStart, end - unparsedStart);
        }
        return out.toByteArray();
    }

    // ==================== WORDBOX '?' Slot Text Fitting ====================

    public static final class WordBoxFitOptions {
        public boolean allowNearLength = true;
    }

    public static final class WordBoxFitResult {
        public final boolean ok;
        public final String error;
        public final byte[] outputBytes;
        public final int totalSlots;
        public final int matchedSlots;
        public final int exactMatches;
        public final int nearMatches;
        public final int unmatchedSlots;
        public final String previewText;
        final int[] wordInputStarts;
        final int[] wordInputEnds;
        final int[] wordPreviewOffsets;

        WordBoxFitResult(boolean ok, String error, byte[] outputBytes, int totalSlots,
                         int matchedSlots, int exactMatches, int nearMatches, int unmatchedSlots,
                         String previewText) {
            this(ok, error, outputBytes, totalSlots, matchedSlots, exactMatches, nearMatches,
                    unmatchedSlots, previewText, null, null, null);
        }

        WordBoxFitResult(boolean ok, String error, byte[] outputBytes, int totalSlots,
                         int matchedSlots, int exactMatches, int nearMatches, int unmatchedSlots,
                         String previewText, int[] wordInputStarts, int[] wordInputEnds,
                         int[] wordPreviewOffsets) {
            this.ok = ok;
            this.error = error;
            this.outputBytes = outputBytes;
            this.totalSlots = totalSlots;
            this.matchedSlots = matchedSlots;
            this.exactMatches = exactMatches;
            this.nearMatches = nearMatches;
            this.unmatchedSlots = unmatchedSlots;
            this.previewText = previewText;
            this.wordInputStarts = wordInputStarts;
            this.wordInputEnds = wordInputEnds;
            this.wordPreviewOffsets = wordPreviewOffsets;
        }

        /**
         * Restituisce l'offset caratteri in {@code previewText} corrispondente
         * alla posizione {@code inputOffset} nel testo sorgente modificato dall'utente.
         */
        public int findPreviewOffsetForInputOffset(int inputOffset) {
            if (previewText == null || previewText.isEmpty()
                    || wordInputStarts == null || wordPreviewOffsets == null
                    || wordInputStarts.length == 0) {
                return 0;
            }
            int wCount = wordInputStarts.length;
            int clamped = Math.max(0, inputOffset);
            int nearest = 0;
            int bestDist = Integer.MAX_VALUE;
            for (int w = 0; w < wCount; w++) {
                int s = wordInputStarts[w];
                int e = wordInputEnds[w];
                if (clamped >= s && clamped <= e) {
                    nearest = w;
                    break;
                }
                int d = (clamped < s) ? (s - clamped) : (clamped - e);
                if (d < bestDist) {
                    bestDist = d;
                    nearest = w;
                }
            }
            if (wordPreviewOffsets[nearest] >= 0) {
                return Math.min(wordPreviewOffsets[nearest], previewText.length());
            }
            for (int delta = 1; delta < wCount; delta++) {
                int left = nearest - delta;
                if (left >= 0 && wordPreviewOffsets[left] >= 0) {
                    return Math.min(wordPreviewOffsets[left], previewText.length());
                }
                int right = nearest + delta;
                if (right < wCount && wordPreviewOffsets[right] >= 0) {
                    return Math.min(wordPreviewOffsets[right], previewText.length());
                }
            }
            return 0;
        }
    }

    private static final class WbSlot {
        final int trackIndex;
        final int eventIndex;
        final int startInText;
        final int qLen;
        final boolean isLineStart;
        String replacement;
        boolean exactMatch;
        int firstWordIndex = -1;
        int lastWordIndex = -1;
        int previewOffset = -1;

        WbSlot(int trackIndex, int eventIndex, int startInText, int qLen, boolean isLineStart) {
            this.trackIndex = trackIndex;
            this.eventIndex = eventIndex;
            this.startInText = startInText;
            this.qLen = qLen;
            this.isLineStart = isLineStart;
        }
    }

    private static final class WbTextWord {
        final String text;
        final int rawLen;
        final int cleanLen;
        final boolean isLineStart;
        final int inputStart;
        final int inputEnd;

        WbTextWord(String text, boolean isLineStart, int inputStart, int inputEnd) {
            this.text = text;
            this.rawLen = text.length();
            String stripped = stripOuterPunct(text);
            this.cleanLen = stripped.length() > 0 ? stripped.length() : this.rawLen;
            this.isLineStart = isLineStart;
            this.inputStart = inputStart;
            this.inputEnd = inputEnd;
        }

        private static String stripOuterPunct(String s) {
            int a = 0;
            int b = s.length();
            while (a < b && isOuterPunct(s.charAt(a))) {
                a++;
            }
            while (b > a && isOuterPunct(s.charAt(b - 1))) {
                b--;
            }
            return s.substring(a, b);
        }

        private static boolean isOuterPunct(char c) {
            return c == ',' || c == '.' || c == ';' || c == ':' || c == '!' || c == '?'
                    || c == '"' || c == '(' || c == ')';
        }

        int bestLenDiff(int targetLen) {
            int d1 = Math.abs(rawLen - targetLen);
            int d2 = Math.abs(cleanLen - targetLen);
            return Math.min(d1, d2);
        }
    }

    public static boolean hasQuestionMarkWordBox(byte[] data) {
        if (data == null || data.length < 14) {
            return false;
        }
        byte[] smf = unwrapRiffSmf(data);
        if (smf == null || smf.length < 14 || !matchesAscii(smf, 0, "MThd")) {
            return false;
        }
        long hdrLen = readUInt32BE(smf, 4);
        if (hdrLen < 6 || 8 + hdrLen > smf.length) {
            return false;
        }
        int pos = (int) (8 + hdrLen);
        while (pos + 8 <= smf.length) {
            boolean isMTrk = matchesAscii(smf, pos, "MTrk");
            long chunkLenLong = readUInt32BE(smf, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > smf.length) {
                break;
            }
            int chunkLen = (int) chunkLenLong;
            if (isMTrk) {
                List<WbSlot> slots = new ArrayList<WbSlot>();
                collectWordBoxQuestionSlots(smf, pos + 8, pos + 8 + chunkLen, 0, slots);
                if (!slots.isEmpty()) {
                    return true;
                }
            }
            pos += 8 + chunkLen;
        }
        return false;
    }

    private static byte[] unwrapRiffSmf(byte[] data) {
        if (matchesAscii(data, 0, "MThd")) {
            return data;
        }
        if (matchesAscii(data, 0, "RIFF") && data.length >= 20 && matchesAscii(data, 8, "RMID")) {
            int pos = 12;
            while (pos + 8 <= data.length) {
                long subLen = readUInt32LE(data, pos + 4);
                if (subLen < 0 || pos + 8L + subLen > data.length) {
                    break;
                }
                if (matchesAscii(data, pos, "data")) {
                    return Arrays.copyOfRange(data, pos + 8, pos + 8 + (int) subLen);
                }
                pos += 8 + (int) subLen;
                if ((subLen & 1L) != 0 && pos < data.length) {
                    pos++;
                }
            }
        }
        return null;
    }

    private static byte[] replaceRiffDataChunk(byte[] data, byte[] newSmf) {
        if (data == null || newSmf == null || data.length < 20
                || !matchesAscii(data, 0, "RIFF") || !matchesAscii(data, 8, "RMID")) {
            return null;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream(data.length + newSmf.length);
        body.write('R');
        body.write('M');
        body.write('I');
        body.write('D');
        int pos = 12;
        boolean replaced = false;
        while (pos + 8 <= data.length) {
            long subLen = readUInt32LE(data, pos + 4);
            if (subLen < 0 || pos + 8L + subLen > data.length) {
                body.write(data, pos, data.length - pos);
                break;
            }
            int subLenInt = (int) subLen;
            int padded = (subLenInt & 1) != 0 ? subLenInt + 1 : subLenInt;
            if (!replaced && matchesAscii(data, pos, "data")) {
                body.write('d');
                body.write('a');
                body.write('t');
                body.write('a');
                writeUInt32LE(body, newSmf.length);
                body.write(newSmf, 0, newSmf.length);
                if ((newSmf.length & 1) != 0) {
                    body.write(0);
                }
                replaced = true;
            } else {
                int copyLen = Math.min(8 + padded, data.length - pos);
                body.write(data, pos, copyLen);
            }
            pos += 8 + padded;
        }
        if (!replaced) {
            return null;
        }
        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + bodyBytes.length);
        out.write('R');
        out.write('I');
        out.write('F');
        out.write('F');
        writeUInt32LE(out, bodyBytes.length);
        out.write(bodyBytes, 0, bodyBytes.length);
        return out.toByteArray();
    }

    private static void collectWordBoxQuestionSlots(byte[] data, int start, int end, int trackIndex,
                                                    List<WbSlot> outSlots) {
        int pos = start;
        int runningStatus = 0;
        int eventIndex = 0;
        while (pos < end) {
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                break;
            }
            pos = delta.nextPos;
            if (pos >= end) {
                break;
            }
            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    break;
                }
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                pos = lenRes.nextPos + (int) lenRes.value;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    break;
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                if (b == 0xF0 && isWordBoxLyricSysEx(data, payloadStart, payloadLen)) {
                    byte[] wbText = extractWordBoxTextBytes(data, payloadStart, payloadLen);
                    boolean eventHasAlphaNum = false;
                    for (int k = 0; k < wbText.length; k++) {
                        if (isWordBoxAlphaNum(wbText[k] & 0xFF)) {
                            eventHasAlphaNum = true;
                            break;
                        }
                    }
                    int i = 0;
                    boolean firstInEvent = true;
                    while (i < wbText.length) {
                        if ((wbText[i] & 0xFF) == '?') {
                            int qStart = i;
                            while (i < wbText.length && (wbText[i] & 0xFF) == '?') {
                                i++;
                            }
                            int qLen = i - qStart;
                            boolean attachedLeft = qStart > 0 && isWordBoxAlphaNum(wbText[qStart - 1] & 0xFF);
                            boolean attachedRight = i < wbText.length && isWordBoxAlphaNum(wbText[i] & 0xFF);
                            if (!attachedLeft && !attachedRight && (!eventHasAlphaNum || qLen >= 2)) {
                                outSlots.add(new WbSlot(trackIndex, eventIndex, qStart, qLen, firstInEvent));
                                firstInEvent = false;
                            }
                        } else {
                            i++;
                        }
                    }
                }
                pos = payloadStart + payloadLen;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                pos += 1 + dataBytes;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                if (pos + dataBytes > end) {
                    break;
                }
                pos += dataBytes;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                pos += 1 + dataBytes;
            }
            eventIndex++;
        }
    }

    private static boolean isWordBoxAlphaNum(int b) {
        return (b >= '0' && b <= '9')
                || (b >= 'A' && b <= 'Z')
                || (b >= 'a' && b <= 'z')
                || (b >= 0xC0 && b <= 0xFF && b != 0xD7 && b != 0xF7)
                || b == 0x8A || b == 0x8C || b == 0x8E
                || b == 0x9A || b == 0x9C || b == 0x9E || b == 0x9F;
    }

    private static List<WbTextWord> tokenizeLyricsForWordBoxFit(String lyricsText) {
        List<WbTextWord> words = new ArrayList<WbTextWord>();
        if (lyricsText == null || lyricsText.isEmpty()) {
            return words;
        }
        int n = lyricsText.length();
        int i = 0;
        boolean firstInLine = true;
        while (i < n) {
            char c = lyricsText.charAt(i);
            if (c == '\r' || c == '\n') {
                firstInLine = true;
                i++;
            } else if (isAsciiWhitespace(c)) {
                i++;
            } else {
                int start = i;
                while (i < n && !isAsciiWhitespace(lyricsText.charAt(i))) {
                    i++;
                }
                words.add(new WbTextWord(lyricsText.substring(start, i), firstInLine, start, i));
                firstInLine = false;
            }
        }
        return words;
    }

    private static boolean isAsciiWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\f';
    }

    public static WordBoxFitResult fitTextIntoWordBox(byte[] data, String lyricsText, WordBoxFitOptions opts) {
        if (data == null || data.length < 14) {
            return new WordBoxFitResult(false, "File non valido o non MIDI", null, 0, 0, 0, 0, 0, "");
        }
        WordBoxFitOptions eff = (opts != null) ? opts : new WordBoxFitOptions();

        // Handle RIFF-MIDI wrapper transparently
        if (matchesAscii(data, 0, "RIFF") && data.length >= 20 && matchesAscii(data, 8, "RMID")) {
            byte[] smf = unwrapRiffSmf(data);
            if (smf == null) {
                return new WordBoxFitResult(false, "Chunk data SMF mancante nel file RIFF-MIDI", null, 0, 0, 0, 0, 0, "");
            }
            WordBoxFitResult inner = fitTextIntoWordBox(smf, lyricsText, eff);
            if (!inner.ok || inner.outputBytes == null) {
                return inner;
            }
            byte[] rewrapped = replaceRiffDataChunk(data, inner.outputBytes);
            if (rewrapped == null) {
                return new WordBoxFitResult(false, "Errore ricostruzione file RIFF-MIDI", null, 0, 0, 0, 0, 0, "");
            }
            return new WordBoxFitResult(true, null, rewrapped, inner.totalSlots, inner.matchedSlots,
                    inner.exactMatches, inner.nearMatches, inner.unmatchedSlots, inner.previewText,
                    inner.wordInputStarts, inner.wordInputEnds, inner.wordPreviewOffsets);
        }

        if (!matchesAscii(data, 0, "MThd")) {
            return new WordBoxFitResult(false, "Intestazione non MIDI", null, 0, 0, 0, 0, 0, "");
        }
        long hdrLen = readUInt32BE(data, 4);
        if (hdrLen < 6 || 8 + hdrLen > data.length) {
            return new WordBoxFitResult(false, "Header MThd non valido", null, 0, 0, 0, 0, 0, "");
        }

        // 1. Collect all '?' slots across all MTrk chunks
        List<WbSlot> slots = new ArrayList<WbSlot>();
        int pos = (int) (8 + hdrLen);
        int trackIdx = 0;
        while (pos + 8 <= data.length) {
            boolean isMTrk = matchesAscii(data, pos, "MTrk");
            long chunkLenLong = readUInt32BE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > data.length) {
                break;
            }
            int chunkLen = (int) chunkLenLong;
            if (isMTrk) {
                collectWordBoxQuestionSlots(data, pos + 8, pos + 8 + chunkLen, trackIdx, slots);
                trackIdx++;
            }
            pos += 8 + chunkLen;
        }

        if (slots.isEmpty()) {
            return new WordBoxFitResult(false, "Nessuna parola '?' WORDBOX trovata in questo MIDI",
                    null, 0, 0, 0, 0, 0, "");
        }

        List<WbTextWord> words = tokenizeLyricsForWordBoxFit(lyricsText);
        if (words.isEmpty()) {
            return new WordBoxFitResult(false, "Inserisci o carica un testo da incastrare",
                    null, slots.size(), 0, 0, 0, slots.size(), "");
        }

        // 2. DP alignment (Needleman-Wunsch with 2:1 merge and 1:2 split support)
        int S = slots.size();
        int W = words.size();
        if ((long) (S + 1) * (long) (W + 1) > 4_000_000L) {
            return new WordBoxFitResult(false, "Testo troppo lungo per l'allineamento automatico",
                    null, S, 0, 0, 0, S, "");
        }

        int[][] dp = new int[S + 1][W + 1];
        byte[][] op = new byte[S + 1][W + 1];
        // op: 1 = match(1:1), 2 = skip slot, 3 = skip word, 4 = 2 words -> 1 slot, 5 = 1 word -> 2 slots
        final int NEG_INF = -1_000_000_000;
        for (int i = 0; i <= S; i++) {
            Arrays.fill(dp[i], NEG_INF);
        }
        dp[0][0] = 0;
        for (int i = 1; i <= S; i++) {
            dp[i][0] = -i; // light penalty for skipping leading header slots
            op[i][0] = 2;
        }
        for (int j = 1; j <= W; j++) {
            dp[0][j] = -j; // light penalty for skipping leading title words
            op[0][j] = 3;
        }

        for (int i = 0; i <= S; i++) {
            for (int j = 0; j <= W; j++) {
                int cur = dp[i][j];
                if (cur <= NEG_INF / 2) {
                    continue;
                }
                // Skip slot
                if (i < S) {
                    int pen = (j == 0 || j == W) ? -1 : -3;
                    if (cur + pen > dp[i + 1][j]) {
                        dp[i + 1][j] = cur + pen;
                        op[i + 1][j] = 2;
                    }
                }
                // Skip word
                if (j < W) {
                    int pen = (i == 0 || i == S) ? -1 : -3;
                    if (cur + pen > dp[i][j + 1]) {
                        dp[i][j + 1] = cur + pen;
                        op[i][j + 1] = 3;
                    }
                }
                // 1:1 match
                if (i < S && j < W) {
                    WbSlot sl = slots.get(i);
                    WbTextWord wd = words.get(j);
                    int diff = wd.bestLenDiff(sl.qLen);
                    int score = NEG_INF;
                    if (diff == 0) {
                        score = 12 + ((sl.isLineStart && wd.isLineStart) ? 2 : 0);
                    } else if (eff.allowNearLength) {
                        if (diff == 1) {
                            score = 5 + ((sl.isLineStart && wd.isLineStart) ? 1 : 0);
                        } else if (diff == 2) {
                            score = 1;
                        } else {
                            score = -3 - Math.min(diff, 6);
                        }
                    }
                    if (score > NEG_INF / 2 && cur + score > dp[i + 1][j + 1]) {
                        dp[i + 1][j + 1] = cur + score;
                        op[i + 1][j + 1] = 1;
                    }
                }
                // 2 words -> 1 slot (e.g. "l'" + "amore" -> "l'amore")
                if (i < S && j + 1 < W) {
                    WbSlot sl = slots.get(i);
                    WbTextWord w1 = words.get(j);
                    WbTextWord w2 = words.get(j + 1);
                    int joinedNoSpace = w1.rawLen + w2.rawLen;
                    int joinedSpace = w1.rawLen + 1 + w2.rawLen;
                    if (joinedNoSpace == sl.qLen || joinedSpace == sl.qLen) {
                        int score = 10;
                        if (cur + score > dp[i + 1][j + 2]) {
                            dp[i + 1][j + 2] = cur + score;
                            op[i + 1][j + 2] = 4;
                        }
                    }
                }
                // 1 word -> 2 slots (e.g. "tutt'a" -> "????" + "?")
                if (i + 1 < S && j < W) {
                    WbSlot s1 = slots.get(i);
                    WbSlot s2 = slots.get(i + 1);
                    if (s1.trackIndex == s2.trackIndex && s1.eventIndex == s2.eventIndex) {
                        WbTextWord wd = words.get(j);
                        int sum = s1.qLen + s2.qLen;
                        if (wd.rawLen == sum || wd.rawLen == sum + 1) {
                            int score = 9;
                            if (cur + score > dp[i + 2][j + 1]) {
                                dp[i + 2][j + 1] = cur + score;
                                op[i + 2][j + 1] = 5;
                            }
                        }
                    }
                }
            }
        }

        // Backtrack
        int bi = S;
        int bj = W;
        while (bi > 0 || bj > 0) {
            byte action = op[bi][bj];
            if (action == 1) {
                WbSlot sl = slots.get(bi - 1);
                WbTextWord wd = words.get(bj - 1);
                int diff = wd.bestLenDiff(sl.qLen);
                if (diff == 0 || eff.allowNearLength) {
                    sl.replacement = wd.text;
                    sl.exactMatch = (diff == 0);
                    sl.firstWordIndex = bj - 1;
                    sl.lastWordIndex = bj - 1;
                }
                bi--;
                bj--;
            } else if (action == 4) {
                WbSlot sl = slots.get(bi - 1);
                WbTextWord w1 = words.get(bj - 2);
                WbTextWord w2 = words.get(bj - 1);
                String combined = (w1.rawLen + w2.rawLen == sl.qLen)
                        ? (w1.text + w2.text) : (w1.text + " " + w2.text);
                sl.replacement = combined;
                sl.exactMatch = (combined.length() == sl.qLen);
                sl.firstWordIndex = bj - 2;
                sl.lastWordIndex = bj - 1;
                bi--;
                bj -= 2;
            } else if (action == 5) {
                WbSlot s1 = slots.get(bi - 2);
                WbSlot s2 = slots.get(bi - 1);
                WbTextWord wd = words.get(bj - 1);
                int cut = Math.min(s1.qLen, wd.text.length());
                String p1 = wd.text.substring(0, cut);
                int p2Start = (wd.text.length() == s1.qLen + s2.qLen + 1 && cut < wd.text.length())
                        ? cut + 1 : cut;
                String p2 = p2Start <= wd.text.length() ? wd.text.substring(p2Start) : "";
                s1.replacement = p1;
                s1.exactMatch = (p1.length() == s1.qLen);
                s1.firstWordIndex = bj - 1;
                s1.lastWordIndex = bj - 1;
                s2.replacement = p2;
                s2.exactMatch = (p2.length() == s2.qLen);
                s2.firstWordIndex = bj - 1;
                s2.lastWordIndex = bj - 1;
                bi -= 2;
                bj--;
            } else if (action == 2) {
                bi--;
            } else if (action == 3) {
                bj--;
            } else {
                break;
            }
        }

        // Group slots by (trackIndex, eventIndex)
        Map<String, List<WbSlot>> byEvent = new HashMap<String, List<WbSlot>>();
        int matched = 0;
        int exact = 0;
        int near = 0;
        for (int i = 0; i < slots.size(); i++) {
            WbSlot sl = slots.get(i);
            if (sl.replacement != null) {
                matched++;
                if (sl.exactMatch) {
                    exact++;
                } else {
                    near++;
                }
                String key = sl.trackIndex + ":" + sl.eventIndex;
                List<WbSlot> list = byEvent.get(key);
                if (list == null) {
                    list = new ArrayList<WbSlot>();
                    byEvent.put(key, list);
                }
                list.add(sl);
            }
        }

        // 3. Rewrite SMF tracks replacing matched '?' slots inside WORDBOX 04..07 SysEx
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 256);
        int headerEnd = (int) (8 + hdrLen);
        out.write(data, 0, headerEnd);
        StringBuilder preview = new StringBuilder();
        pos = headerEnd;
        trackIdx = 0;
        while (pos + 8 <= data.length) {
            boolean isMTrk = matchesAscii(data, pos, "MTrk");
            long chunkLenLong = readUInt32BE(data, pos + 4);
            if (chunkLenLong < 0 || pos + 8L + chunkLenLong > data.length) {
                out.write(data, pos, data.length - pos);
                break;
            }
            int chunkLen = (int) chunkLenLong;
            if (isMTrk) {
                byte[] patched = applyWordBoxSlotsToTrack(data, pos + 8, pos + 8 + chunkLen,
                        trackIdx, byEvent, preview);
                out.write('M');
                out.write('T');
                out.write('r');
                out.write('k');
                writeUInt32BE(out, patched.length);
                out.write(patched, 0, patched.length);
                trackIdx++;
            } else {
                out.write(data, pos, 8 + chunkLen);
            }
            pos += 8 + chunkLen;
        }

        int[] wordInputStarts = new int[W];
        int[] wordInputEnds = new int[W];
        int[] wordPreviewOffsets = new int[W];
        for (int w = 0; w < W; w++) {
            WbTextWord wd = words.get(w);
            wordInputStarts[w] = wd.inputStart;
            wordInputEnds[w] = wd.inputEnd;
            wordPreviewOffsets[w] = -1;
        }
        for (int i = 0; i < slots.size(); i++) {
            WbSlot sl = slots.get(i);
            if (sl.previewOffset >= 0 && sl.firstWordIndex >= 0 && sl.lastWordIndex >= sl.firstWordIndex) {
                for (int w = sl.firstWordIndex; w <= sl.lastWordIndex && w < W; w++) {
                    if (wordPreviewOffsets[w] < 0) {
                        wordPreviewOffsets[w] = sl.previewOffset;
                    }
                }
            }
        }

        return new WordBoxFitResult(true, null, out.toByteArray(), S, matched, exact, near,
                S - matched, preview.toString(), wordInputStarts, wordInputEnds, wordPreviewOffsets);
    }

    private static byte[] applyWordBoxSlotsToTrack(byte[] data, int start, int end, int trackIndex,
                                                   Map<String, List<WbSlot>> byEvent, StringBuilder preview) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start + 128);
        int pos = start;
        int runningStatus = 0;
        int eventIndex = 0;
        while (pos < end) {
            int eventStart = pos;
            VlqResult delta = readVlq(data, pos, end);
            if (!delta.ok) {
                out.write(data, eventStart, end - eventStart);
                return out.toByteArray();
            }
            pos = delta.nextPos;
            if (pos >= end) {
                out.write(data, eventStart, end - eventStart);
                return out.toByteArray();
            }
            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 >= end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                VlqResult lenRes = readVlq(data, pos + 2, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int nextPos = lenRes.nextPos + (int) lenRes.value;
                out.write(data, eventStart, nextPos - eventStart);
                pos = nextPos;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                VlqResult lenRes = readVlq(data, pos + 1, end);
                if (!lenRes.ok || lenRes.value < 0 || lenRes.nextPos + lenRes.value > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int payloadStart = lenRes.nextPos;
                int payloadLen = (int) lenRes.value;
                int nextPos = payloadStart + payloadLen;
                if (b == 0xF0 && isWordBoxLyricSysEx(data, payloadStart, payloadLen)) {
                    byte[] wbText = extractWordBoxTextBytes(data, payloadStart, payloadLen);
                    List<WbSlot> evSlots = byEvent.get(trackIndex + ":" + eventIndex);
                    byte[] finalText = wbText;
                    int[] slotOffsetsInLine = null;
                    if (evSlots != null && !evSlots.isEmpty()) {
                        slotOffsetsInLine = new int[evSlots.size()];
                        ByteArrayOutputStream tb = new ByteArrayOutputStream(wbText.length + 16);
                        int cursor = 0;
                        for (int si = 0; si < evSlots.size(); si++) {
                            WbSlot sl = evSlots.get(si);
                            if (sl.startInText > cursor) {
                                tb.write(wbText, cursor, sl.startInText - cursor);
                            }
                            slotOffsetsInLine[si] = new String(tb.toByteArray(), MIDI_TEXT_CHARSET)
                                    .replace("\r\n", "\n").replace('\r', '\n').length();
                            byte[] repBytes = sl.replacement.getBytes(MIDI_TEXT_CHARSET);
                            tb.write(repBytes, 0, repBytes.length);
                            cursor = sl.startInText + sl.qLen;
                        }
                        if (cursor < wbText.length) {
                            tb.write(wbText, cursor, wbText.length - cursor);
                        }
                        finalText = tb.toByteArray();
                    }
                    String lineStr = new String(finalText, MIDI_TEXT_CHARSET)
                            .replace("\r\n", "\n").replace('\r', '\n');
                    if (!lineStr.trim().isEmpty()) {
                        int linePreviewStart = preview.length();
                        if (evSlots != null && slotOffsetsInLine != null) {
                            for (int si = 0; si < evSlots.size(); si++) {
                                evSlots.get(si).previewOffset = linePreviewStart + slotOffsetsInLine[si];
                            }
                        }
                        preview.append(lineStr);
                        if (!lineStr.endsWith("\n")) {
                            preview.append('\n');
                        }
                    }
                    boolean hasF7 = payloadLen > 5 && (data[payloadStart + payloadLen - 1] & 0xFF) == 0xF7;
                    writeVlq(out, delta.value);
                    out.write(0xF0);
                    writeVlq(out, 5 + finalText.length + (hasF7 ? 1 : 0));
                    out.write(data, payloadStart, 5);
                    out.write(finalText, 0, finalText.length);
                    if (hasF7) {
                        out.write(0xF7);
                    }
                    pos = nextPos;
                    eventIndex++;
                    continue;
                }
                out.write(data, eventStart, nextPos - eventStart);
                pos = nextPos;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                out.write(data, eventStart, nextPos - eventStart);
                pos = nextPos;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                int nextPos = pos + dataBytes;
                if (nextPos > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                out.write(data, eventStart, nextPos - eventStart);
                pos = nextPos;
            } else {
                if (b < 0xF8) {
                    runningStatus = 0;
                }
                int dataBytes = (b == 0xF1 || b == 0xF3) ? 1 : (b == 0xF2 ? 2 : 0);
                int nextPos = pos + 1 + dataBytes;
                if (nextPos > end) {
                    out.write(data, eventStart, end - eventStart);
                    return out.toByteArray();
                }
                out.write(data, eventStart, nextPos - eventStart);
                pos = nextPos;
            }
            eventIndex++;
        }
        return out.toByteArray();
    }
}
