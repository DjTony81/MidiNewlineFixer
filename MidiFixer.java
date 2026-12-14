import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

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

    public static final class Options {
        public byte targetByte = CR;
        public boolean fixLyric = true;
        public boolean fixText = true;
        public boolean fixCrossEvent = true;
        public boolean collapseDuplicates = true;
        public boolean stripLeadingNewlines = true;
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

        public Result(boolean validMidi, boolean riffMidi, int lyricFixes, int textFixes,
                      int crossEventFixes, int tracksModified, byte[] outputBytes, String error) {
            this.validMidi = validMidi;
            this.riffMidi = riffMidi;
            this.lyricFixes = lyricFixes;
            this.textFixes = textFixes;
            this.crossEventFixes = crossEventFixes;
            this.tracksModified = tracksModified;
            this.outputBytes = outputBytes;
            this.error = error;
        }

        public int totalFixes() {
            return lyricFixes + textFixes;
        }

        public boolean modified() {
            return totalFixes() > 0 && outputBytes != null;
        }
    }

    private MidiFixer() {}

    public static Result fixBytes(byte[] data, Options options) {
        if (data == null || data.length < 14) {
            return new Result(false, false, 0, 0, 0, 0, null, "File troppo corto o non MIDI");
        }
        if (matchesAscii(data, 0, "RIFF") && data.length >= 20 && matchesAscii(data, 8, "RMID")) {
            return fixRiffMidi(data, options);
        }
        if (matchesAscii(data, 0, "MThd")) {
            return fixSmf(data, options, false);
        }
        return new Result(false, false, 0, 0, 0, 0, null, "Intestazione non MIDI (atteso MThd o RIFF/RMID)");
    }

    public static Result fixFile(Path inputFile, Path outputFile, Options options) throws IOException {
        byte[] data = Files.readAllBytes(inputFile);
        Result res = fixBytes(data, options);
        if (!res.validMidi || res.totalFixes() == 0 || options.dryRun) {
            return res;
        }

        Path target = (outputFile != null) ? outputFile : inputFile;
        boolean inPlace = target.toAbsolutePath().normalize()
                .equals(inputFile.toAbsolutePath().normalize());
        if (inPlace && Files.isSymbolicLink(inputFile)) {
            target = inputFile.toRealPath();
        }

        if (inPlace && options.createBackup) {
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
            Files.write(tmp, res.outputBytes);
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

        return res;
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

        if (lyricFixes + textFixes == 0) {
            return new Result(true, true, 0, 0, 0, 0, null, null);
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

        return new Result(true, true, lyricFixes, textFixes, crossFixes, tracksMod, out.toByteArray(), null);
    }

    private static Result fixSmf(byte[] data, Options options, boolean fromRiff) {
        long headerLen = readUInt32BE(data, 4);
        if (headerLen < 6 || 8L + headerLen > data.length) {
            return new Result(false, fromRiff, 0, 0, 0, 0, null, "Intestazione MThd non valida");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        int pos = (int) (8L + headerLen);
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
                TrackResult tr = fixTrack(data, payloadStart, payloadStart + chunkLen, options);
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
        return new Result(true, fromRiff, lyricFixes, textFixes, crossFixes, tracksMod, outBytes, null);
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

    private static TrackResult fixTrack(byte[] data, int start, int end, Options options) {
        TrackResult tr = new TrackResult();
        List<TrackEvent> events = new ArrayList<TrackEvent>();

        int pos = start;
        int runningStatus = 0;
        int unparsedStart = -1;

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
                if (payloadLen > 0 && (metaType == META_LYRIC || metaType == META_TEXT)) {
                    for (int k = payloadStart; k < nextPos; k++) {
                        if (!isNewline(data[k])) {
                            ev.hasNonNewlineMetaPayload = true;
                            break;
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
        boolean seenContent = false;
        byte target = options.targetByte;

        for (int idx = 0; idx < events.size(); idx++) {
            TrackEvent ev = events.get(idx);
            if (!ev.isTargetMeta) {
                if (ev.hasNonEmptyMetaPayload) {
                    if (ev.metaType == META_LYRIC) {
                        lastText = null;
                        if (ev.hasNonNewlineMetaPayload) {
                            seenContent = true;
                        }
                    } else if (ev.metaType == META_TEXT) {
                        lastLyric = null;
                        if (ev.hasNonNewlineMetaPayload) {
                            seenContent = true;
                        }
                    }
                }
                continue;
            }

            // 0. Strip leading 0D/0A before the first actual text content in the track
            if (options.stripLeadingNewlines && !seenContent && ev.payload.length > 0) {
                int lead = 0;
                while (lead < ev.payload.length && isNewline(ev.payload[lead])) {
                    lead++;
                }
                if (lead > 0) {
                    ev.payload = Arrays.copyOfRange(ev.payload, lead, ev.payload.length);
                    if (ev.metaType == META_LYRIC) {
                        tr.lyricFixes += lead;
                    } else {
                        tr.textFixes += lead;
                    }
                    if (ev.payload.length == 0) {
                        ev.removed = true;
                        continue;
                    }
                }
            }

            // 1. Intra-event pairs / consecutive newline runs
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

            // 2. Cross-event boundary pair with previous event of the same metaType
            if (options.fixCrossEvent && (options.collapseDuplicates || !ir.leadingPaired)) {
                TrackEvent prev = (ev.metaType == META_LYRIC) ? lastLyric : lastText;
                if (prev != null && !prev.removed
                        && (options.collapseDuplicates || !prev.trailingPaired)
                        && prev.payload.length > 0 && ev.payload.length > 0) {
                    byte prevLast = prev.payload[prev.payload.length - 1];
                    byte curFirst = ev.payload[0];
                    boolean isMixedPair = (prevLast == CR && curFirst == LF) || (prevLast == LF && curFirst == CR);
                    boolean isSamePair = options.collapseDuplicates
                            && ((prevLast == CR && curFirst == CR) || (prevLast == LF && curFirst == LF));
                    if (isMixedPair || isSamePair) {
                        if (prevLast == target) {
                            // Keep prevLast, strip curFirst
                            prev.trailingPaired = true;
                            ev.payload = Arrays.copyOfRange(ev.payload, 1, ev.payload.length);
                            if (ev.payload.length == 0) {
                                ev.removed = true;
                            }
                        } else if (curFirst == target) {
                            // Keep curFirst, strip prevLast
                            prev.payload = Arrays.copyOfRange(prev.payload, 0, prev.payload.length - 1);
                            if (prev.payload.length == 0) {
                                prev.removed = true;
                            }
                            if (ev.payload.length == 1) {
                                ev.trailingPaired = true;
                            }
                        } else {
                            // Both are non-target (e.g. LF + LF with target CR): replace prevLast with target, strip curFirst
                            prev.payload[prev.payload.length - 1] = target;
                            prev.trailingPaired = true;
                            ev.payload = Arrays.copyOfRange(ev.payload, 1, ev.payload.length);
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

            if (!ev.removed && ev.payload.length > 0) {
                seenContent = true;
                if (ev.metaType == META_LYRIC) {
                    lastLyric = ev;
                    lastText = null;
                } else {
                    lastText = ev;
                    lastLyric = null;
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
                while (j < len && isNewline(payload[j])) {
                    j++;
                }
                int runLen = j - i;
                if (runLen >= 2) {
                    if (i == 0) {
                        firstWasCollapsed = true;
                    }
                    if (buf == null) {
                        buf = new byte[len];
                        System.arraycopy(payload, 0, buf, 0, i);
                        outPos = i;
                    }
                    buf[outPos++] = target;
                    fixes += (runLen - 1);
                    i = j;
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

    public static final class PreviewData {
        public final Result fixResult;
        public final String beforeText;
        public final String afterText;
        public final String beforeMarkers;
        public final String afterMarkers;
        public final int beforeLines;
        public final int afterLines;
        public final int eventCount;

        public PreviewData(Result fixResult, String beforeText, String afterText,
                           String beforeMarkers, String afterMarkers,
                           int beforeLines, int afterLines, int eventCount) {
            this.fixResult = fixResult;
            this.beforeText = beforeText;
            this.afterText = afterText;
            this.beforeMarkers = beforeMarkers;
            this.afterMarkers = afterMarkers;
            this.beforeLines = beforeLines;
            this.afterLines = afterLines;
            this.eventCount = eventCount;
        }
    }

    private static final Charset MIDI_TEXT_CHARSET = resolveMidiCharset();

    private static Charset resolveMidiCharset() {
        try {
            return Charset.forName("windows-1252");
        } catch (Exception e) {
            return StandardCharsets.ISO_8859_1;
        }
    }

    public static PreviewData buildPreview(byte[] data, Options options) {
        Result res = fixBytes(data, options);
        if (!res.validMidi) {
            return new PreviewData(res, "", "", "", "", 0, 0, 0);
        }
        List<TimedTextEvent> beforeEvents = extractTimedTextEvents(data, options);
        String beforeText = renderTimedEvents(beforeEvents, false);
        String beforeMarkers = renderTimedEvents(beforeEvents, true);

        String afterText;
        String afterMarkers;
        if (res.modified()) {
            List<TimedTextEvent> afterEvents = extractTimedTextEvents(res.outputBytes, options);
            afterText = renderTimedEvents(afterEvents, false);
            afterMarkers = renderTimedEvents(afterEvents, true);
        } else {
            afterText = beforeText;
            afterMarkers = beforeMarkers;
        }

        return new PreviewData(res, beforeText, afterText, beforeMarkers, afterMarkers,
                countLines(beforeText), countLines(afterText), beforeEvents.size());
    }

    private static final class TimedTextEvent {
        final long tick;
        final int trackIndex;
        final int seq;
        final byte[] payload;

        TimedTextEvent(long tick, int trackIndex, int seq, byte[] payload) {
            this.tick = tick;
            this.trackIndex = trackIndex;
            this.seq = seq;
            this.payload = payload;
        }
    }

    private static List<TimedTextEvent> extractTimedTextEvents(byte[] data, Options options) {
        byte[] smf = unwrapSmfForPreview(data);
        List<TimedTextEvent> out = new ArrayList<TimedTextEvent>();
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
            Collections.sort(out, new Comparator<TimedTextEvent>() {
                @Override
                public int compare(TimedTextEvent a, TimedTextEvent b) {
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
                                              List<TimedTextEvent> out) {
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
                boolean isTarget = (metaType == META_LYRIC && options.fixLyric)
                        || (metaType == META_TEXT && options.fixText);
                if (isTarget) {
                    out.add(new TimedTextEvent(tick, trackIndex, seq++,
                            Arrays.copyOfRange(data, payloadStart, nextPos)));
                }
                pos = nextPos;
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
        return seq;
    }

    /**
     * Renders text events the way karaoke/MIDI players affected by the CRLF bug display them:
     * both 0x0D (CR) and 0x0A (LF) advance to a new line, so a paired 0D 0A visibly creates
     * an extra blank line.
     */
    private static String renderTimedEvents(List<TimedTextEvent> events, boolean showMarkers) {
        StringBuilder sb = new StringBuilder();
        ByteArrayOutputStream chunk = new ByteArrayOutputStream();
        for (TimedTextEvent ev : events) {
            byte[] payload = ev.payload;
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
                } else if (b != 0x00) {
                    chunk.write(b);
                }
            }
            if (chunk.size() > 0) {
                sb.append(new String(chunk.toByteArray(), MIDI_TEXT_CHARSET));
                chunk.reset();
            }
        }
        return sb.toString();
    }

    private static int countLines(String text) {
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
}
