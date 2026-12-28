import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Lossless editable model of a Standard MIDI File (SMF) or RIFF-MIDI (.rmi).
 * Supports per-channel mixer editing (GM Program Change, CC 7/10/91/93, transpose, mute/solo),
 * Tempo BPM editing/scaling, metadata editing, and full MIDI event list CRUD.
 * Pure Java 8, zero external dependencies.
 */
public final class MidiEditorModel {

    public static final Charset MIDI_CHARSET = Charset.forName("windows-1252");
    public static final long MAX_TICK = 0x0FFFFFFFL;

    public static final String[] GM_INSTRUMENTS = {
        "Acoustic Grand Piano", "Bright Acoustic Piano", "Electric Grand Piano", "Honky-tonk Piano",
        "Electric Piano 1", "Electric Piano 2", "Harpsichord", "Clavinet",
        "Celesta", "Glockenspiel", "Music Box", "Vibraphone",
        "Marimba", "Xylophone", "Tubular Bells", "Dulcimer",
        "Drawbar Organ", "Percussive Organ", "Rock Organ", "Church Organ",
        "Reed Organ", "Accordion", "Harmonica", "Tango Accordion",
        "Acoustic Guitar (nylon)", "Acoustic Guitar (steel)", "Electric Guitar (jazz)", "Electric Guitar (clean)",
        "Electric Guitar (muted)", "Overdriven Guitar", "Distortion Guitar", "Guitar Harmonics",
        "Acoustic Bass", "Electric Bass (finger)", "Electric Bass (pick)", "Fretless Bass",
        "Slap Bass 1", "Slap Bass 2", "Synth Bass 1", "Synth Bass 2",
        "Violin", "Viola", "Cello", "Contrabass",
        "Tremolo Strings", "Pizzicato Strings", "Orchestral Harp", "Timpani",
        "String Ensemble 1", "String Ensemble 2", "Synth Strings 1", "Synth Strings 2",
        "Choir Aahs", "Voice Oohs", "Synth Choir", "Orchestra Hit",
        "Trumpet", "Trombone", "Tuba", "Muted Trumpet",
        "French Horn", "Brass Section", "Synth Brass 1", "Synth Brass 2",
        "Soprano Sax", "Alto Sax", "Tenor Sax", "Baritone Sax",
        "Oboe", "English Horn", "Bassoon", "Clarinet",
        "Piccolo", "Flute", "Recorder", "Pan Flute",
        "Blown Bottle", "Shakuhachi", "Whistle", "Ocarina",
        "Lead 1 (square)", "Lead 2 (sawtooth)", "Lead 3 (calliope)", "Lead 4 (chiff)",
        "Lead 5 (charang)", "Lead 6 (voice)", "Lead 7 (fifths)", "Lead 8 (bass + lead)",
        "Pad 1 (new age)", "Pad 2 (warm)", "Pad 3 (polysynth)", "Pad 4 (choir)",
        "Pad 5 (bowed)", "Pad 6 (metallic)", "Pad 7 (halo)", "Pad 8 (sweep)",
        "FX 1 (rain)", "FX 2 (soundtrack)", "FX 3 (crystal)", "FX 4 (atmosphere)",
        "FX 5 (brightness)", "FX 6 (goblins)", "FX 7 (echoes)", "FX 8 (sci-fi)",
        "Sitar", "Banjo", "Shamisen", "Koto",
        "Kalimba", "Bagpipe", "Fiddle", "Shanai",
        "Tinkle Bell", "Agogo", "Steel Drums", "Woodblock",
        "Taiko Drum", "Melodic Tom", "Synth Drum", "Reverse Cymbal",
        "Guitar Fret Noise", "Breath Noise", "Seashore", "Bird Tweet",
        "Telephone Ring", "Helicopter", "Applause", "Gunshot"
    };

    private static final String[] NOTE_NAMES = {
        "C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"
    };

    public enum EventKind {
        NOTE_ON("Note On"),
        NOTE_OFF("Note Off"),
        POLY_AFTERTOUCH("Poly AT"),
        CONTROL_CHANGE("CC"),
        PROGRAM_CHANGE("Program"),
        CHANNEL_AFTERTOUCH("Chan AT"),
        PITCH_BEND("Pitch Bend"),
        META("Meta"),
        SYSEX("SysEx");

        public final String label;

        EventKind(String label) {
            this.label = label;
        }
    }

    public static final class MidiEventItem {
        public long id;
        public int trackIndex;
        public long tick;
        public int status;     // 0x80..0xEF for channel, 0xFF for meta, 0xF0/0xF7 for SysEx
        public int metaType;   // valid when status == 0xFF
        public int data1;      // valid for channel messages
        public int data2;      // valid for 2-data-byte channel messages
        public byte[] payload; // valid for Meta / SysEx (SysEx includes trailing 0xF7 if present)
        public int orderHint;  // preserves original tie-break order on same tick

        public EventKind getKind() {
            if (status == 0xFF) {
                return EventKind.META;
            }
            if (status == 0xF0 || status == 0xF7) {
                return EventKind.SYSEX;
            }
            int hi = status & 0xF0;
            switch (hi) {
                case 0x80: return EventKind.NOTE_OFF;
                case 0x90: return (data2 == 0) ? EventKind.NOTE_OFF : EventKind.NOTE_ON;
                case 0xA0: return EventKind.POLY_AFTERTOUCH;
                case 0xB0: return EventKind.CONTROL_CHANGE;
                case 0xC0: return EventKind.PROGRAM_CHANGE;
                case 0xD0: return EventKind.CHANNEL_AFTERTOUCH;
                case 0xE0: return EventKind.PITCH_BEND;
                default: return EventKind.META;
            }
        }

        public boolean isChannelEvent() {
            return status >= 0x80 && status <= 0xEF;
        }

        public int getChannel() {
            return isChannelEvent() ? (status & 0x0F) : -1;
        }

        public void setChannel(int ch) {
            if (isChannelEvent()) {
                status = (status & 0xF0) | (ch & 0x0F);
            }
        }

        public boolean isTempoEvent() {
            return status == 0xFF && metaType == 0x51 && payload != null && payload.length == 3;
        }

        public double getTempoBpm() {
            if (!isTempoEvent()) {
                return 120.0;
            }
            int us = ((payload[0] & 0xFF) << 16) | ((payload[1] & 0xFF) << 8) | (payload[2] & 0xFF);
            if (us <= 0) {
                return 120.0;
            }
            return 60_000_000.0 / us;
        }

        public void setTempoBpm(double bpm) {
            double clamped = Math.max(20.0, Math.min(300.0, bpm));
            int us = (int) Math.round(60_000_000.0 / clamped);
            if (us < 1) {
                us = 1;
            }
            status = 0xFF;
            metaType = 0x51;
            payload = new byte[]{
                (byte) ((us >> 16) & 0xFF),
                (byte) ((us >> 8) & 0xFF),
                (byte) (us & 0xFF)
            };
        }

        public String formatDataSummary() {
            if (status == 0xFF) {
                return String.format("FF %02X (%s)", metaType, metaTypeName(metaType));
            }
            if (status == 0xF0 || status == 0xF7) {
                int len = (payload == null) ? 0 : payload.length;
                return String.format("%02X (%d byte)", status, len);
            }
            int hi = status & 0xF0;
            switch (hi) {
                case 0x80:
                case 0x90:
                    return formatNoteName(data1) + ", vel=" + data2;
                case 0xA0:
                    return formatNoteName(data1) + ", press=" + data2;
                case 0xB0:
                    return "CC " + data1 + " = " + data2;
                case 0xC0:
                    return "PC " + data1;
                case 0xD0:
                    return "Press " + data1;
                case 0xE0: {
                    int bend = ((data2 & 0x7F) << 7) | (data1 & 0x7F);
                    return "Bend " + (bend - 8192);
                }
                default:
                    return data1 + ", " + data2;
            }
        }

        public String formatDetail() {
            if (status == 0xFF) {
                if (metaType == 0x51 && payload != null && payload.length == 3) {
                    int us = ((payload[0] & 0xFF) << 16) | ((payload[1] & 0xFF) << 8) | (payload[2] & 0xFF);
                    return String.format("%.2f BPM (%d µs/quarto)", getTempoBpm(), us);
                }
                if (metaType == 0x58 && payload != null && payload.length >= 2) {
                    int num = payload[0] & 0xFF;
                    int den = 1 << (payload[1] & 0x07);
                    return num + "/" + den;
                }
                if (metaType == 0x59 && payload != null && payload.length >= 2) {
                    int sf = payload[0]; // signed
                    int mi = payload[1] & 0xFF;
                    return formatKeySignature(sf, mi);
                }
                if (metaType >= 0x01 && metaType <= 0x07) {
                    String txt = (payload == null) ? "" : new String(payload, MIDI_CHARSET);
                    return txt.replace("\r", "\\r").replace("\n", "\\n");
                }
                return bytesToHex(payload, 24);
            }
            if (status == 0xF0 || status == 0xF7) {
                if (payload != null && payload.length >= 5
                        && (payload[0] & 0xFF) == 0x00 && (payload[1] & 0xFF) == 0x20
                        && (payload[2] & 0xFF) == 0x24 && (payload[3] & 0xFF) == 0x00) {
                    int cmd = payload[4] & 0xFF;
                    if (cmd >= 0x04 && cmd <= 0x07) {
                        int textEnd = payload.length;
                        if (textEnd > 5 && (payload[textEnd - 1] & 0xFF) == 0xF7) {
                            textEnd--;
                        }
                        String txt = new String(payload, 5, Math.max(0, textEnd - 5), MIDI_CHARSET);
                        return "WORDBOX riga " + (cmd - 0x03) + ": " + txt;
                    }
                    return "WORDBOX cmd " + String.format("%02X", cmd) + " [" + bytesToHex(payload, 16) + "]";
                }
                return bytesToHex(payload, 24);
            }
            int hi = status & 0xF0;
            if (hi == 0xB0) {
                return ccName(data1) + " (" + data2 + ")";
            }
            if (hi == 0xC0) {
                if (getChannel() == 9) {
                    return "Drum Kit #" + data1;
                }
                return (data1 >= 0 && data1 < GM_INSTRUMENTS.length) ? GM_INSTRUMENTS[data1] : ("Program " + data1);
            }
            if (hi == 0x90 && data2 > 0 && getChannel() == 9) {
                return "Batteria " + formatNoteName(data1) + " (vel " + data2 + ")";
            }
            return formatDataSummary();
        }

        public MidiEventItem copy(long newId) {
            MidiEventItem c = new MidiEventItem();
            c.id = newId;
            c.trackIndex = this.trackIndex;
            c.tick = this.tick;
            c.status = this.status;
            c.metaType = this.metaType;
            c.data1 = this.data1;
            c.data2 = this.data2;
            c.payload = (this.payload == null) ? null : Arrays.copyOf(this.payload, this.payload.length);
            c.orderHint = this.orderHint;
            return c;
        }
    }

    public static final class TrackData {
        public final List<MidiEventItem> events = new ArrayList<MidiEventItem>();
        public long endOfTrackTick = 0L;
    }

    public static final class ChannelSummary {
        public final int channel; // 0..15
        public boolean active;
        public int noteCount;
        public int eventCount;
        public int primaryTrack;
        public String label;
        public int program = 0;
        public boolean hasProgram;
        public int volume = 100;
        public boolean hasVolume;
        public int pan = 64;
        public boolean hasPan;
        public int reverb = 40;
        public boolean hasReverb;
        public int chorus = 0;
        public boolean hasChorus;
        public int transpose = 0;
        public boolean muted = false;
        public boolean solo = false;

        public ChannelSummary(int channel) {
            this.channel = channel;
            this.label = (channel == 9) ? "Batteria (GM Ch 10)" : ("Canale " + (channel + 1));
        }
    }

    private int smfFormat;
    private int division;
    private final List<TrackData> tracks = new ArrayList<TrackData>();
    private final List<Object> chunkOrder = new ArrayList<Object>();
    private byte[] trailingAfterTracks = new byte[0];

    // RIFF-MIDI wrapper preservation
    private boolean riffMidi = false;
    private byte[] riffPrefix = null;
    private byte[] riffSuffix = null;

    private long nextEventId = 1L;
    private int nextOrderHint = 1;

    private MidiEditorModel() {
    }

    public int getSmfFormat() {
        return smfFormat;
    }

    public int getDivision() {
        return division;
    }

    public boolean isRiffMidi() {
        return riffMidi;
    }

    public int getTrackCount() {
        return tracks.size();
    }

    public TrackData getTrack(int index) {
        return tracks.get(index);
    }

    public long allocateEventId() {
        return nextEventId++;
    }

    public int allocateOrderHint() {
        return nextOrderHint++;
    }

    public List<MidiEventItem> getAllEvents() {
        List<MidiEventItem> all = new ArrayList<MidiEventItem>();
        for (int t = 0; t < tracks.size(); t++) {
            all.addAll(tracks.get(t).events);
        }
        Collections.sort(all, new Comparator<MidiEventItem>() {
            @Override
            public int compare(MidiEventItem a, MidiEventItem b) {
                int c = Long.compare(a.tick, b.tick);
                if (c != 0) return c;
                c = Integer.compare(a.trackIndex, b.trackIndex);
                if (c != 0) return c;
                return Integer.compare(a.orderHint, b.orderHint);
            }
        });
        return all;
    }

    /**
     * Pairs each Note On (0x90 vel > 0) with its matching Note Off (0x80 or 0x90 vel == 0)
     * on the same (trackIndex, channel, pitch) in chronological FIFO order.
     * Returns a map from Note On event id -> paired Note Off event.
     */
    public java.util.Map<Long, MidiEventItem> buildNoteOffMap() {
        List<MidiEventItem> all = getAllEvents();
        java.util.Map<Long, MidiEventItem> result = new java.util.HashMap<Long, MidiEventItem>();
        java.util.Map<Long, java.util.ArrayDeque<MidiEventItem>> openSameTrack =
                new java.util.HashMap<Long, java.util.ArrayDeque<MidiEventItem>>();
        java.util.Set<Long> usedOffIds = new java.util.HashSet<Long>();

        // Pass 1: pair Note On -> Note Off within the same (trackIndex, channel, pitch)
        for (int i = 0; i < all.size(); i++) {
            MidiEventItem ev = all.get(i);
            EventKind k = ev.getKind();
            if (k != EventKind.NOTE_ON && k != EventKind.NOTE_OFF) {
                continue;
            }
            long key = (((long) ev.trackIndex) << 12) | (((long) (ev.getChannel() & 0x0F)) << 8) | (ev.data1 & 0x7F);
            if (k == EventKind.NOTE_ON) {
                java.util.ArrayDeque<MidiEventItem> q = openSameTrack.get(Long.valueOf(key));
                if (q == null) {
                    q = new java.util.ArrayDeque<MidiEventItem>();
                    openSameTrack.put(Long.valueOf(key), q);
                }
                q.addLast(ev);
            } else {
                java.util.ArrayDeque<MidiEventItem> q = openSameTrack.get(Long.valueOf(key));
                if (q != null && !q.isEmpty()) {
                    MidiEventItem on = q.removeFirst();
                    result.put(Long.valueOf(on.id), ev);
                    usedOffIds.add(Long.valueOf(ev.id));
                }
            }
        }

        // Pass 2 (SMF Format 0/1 only): pair any remaining unpaired Note On -> Note Off across tracks on same (port, channel, pitch)
        if (smfFormat != 2) {
            int[] trackPort = new int[tracks.size()];
            java.util.Map<Long, java.util.ArrayDeque<MidiEventItem>> openCrossTrack =
                    new java.util.HashMap<Long, java.util.ArrayDeque<MidiEventItem>>();
            for (int i = 0; i < all.size(); i++) {
                MidiEventItem ev = all.get(i);
                if (ev.status == 0xFF && ev.metaType == 0x21 && ev.payload != null && ev.payload.length >= 1
                        && ev.trackIndex >= 0 && ev.trackIndex < trackPort.length) {
                    trackPort[ev.trackIndex] = ev.payload[0] & 0xFF;
                    continue;
                }
                EventKind k = ev.getKind();
                if (k != EventKind.NOTE_ON && k != EventKind.NOTE_OFF) {
                    continue;
                }
                if (k == EventKind.NOTE_ON && result.containsKey(Long.valueOf(ev.id))) {
                    continue;
                }
                if (k == EventKind.NOTE_OFF && usedOffIds.contains(Long.valueOf(ev.id))) {
                    continue;
                }
                int port = (ev.trackIndex >= 0 && ev.trackIndex < trackPort.length) ? trackPort[ev.trackIndex] : 0;
                long key = (((long) port) << 12) | (((long) (ev.getChannel() & 0x0F)) << 8) | (ev.data1 & 0x7F);
                if (k == EventKind.NOTE_ON) {
                    java.util.ArrayDeque<MidiEventItem> q = openCrossTrack.get(Long.valueOf(key));
                    if (q == null) {
                        q = new java.util.ArrayDeque<MidiEventItem>();
                        openCrossTrack.put(Long.valueOf(key), q);
                    }
                    q.addLast(ev);
                } else {
                    java.util.ArrayDeque<MidiEventItem> q = openCrossTrack.get(Long.valueOf(key));
                    if (q != null && !q.isEmpty()) {
                        MidiEventItem on = q.removeFirst();
                        result.put(Long.valueOf(on.id), ev);
                    }
                }
            }
        }
        return result;
    }

    public static long getNoteDurationTicks(MidiEventItem noteOn, java.util.Map<Long, MidiEventItem> noteOffMap) {
        if (noteOn == null || noteOffMap == null) {
            return -1L;
        }
        MidiEventItem off = noteOffMap.get(Long.valueOf(noteOn.id));
        if (off == null) {
            return -1L;
        }
        return Math.max(0L, off.tick - noteOn.tick);
    }

    public MidiEventItem addNoteWithDuration(int trackIndex, long tick, int channel,
            int pitch, int velocity, long durationTicks) {
        int ch = channel & 0x0F;
        int note = clamp7(pitch);
        int vel = Math.max(1, clamp7(velocity));
        long startTick = clampTick(tick);
        long dur = Math.max(0L, durationTicks);
        long endTick = clampTick(startTick + dur);

        MidiEventItem on = new MidiEventItem();
        on.trackIndex = trackIndex;
        on.tick = startTick;
        on.status = 0x90 | ch;
        on.data1 = note;
        on.data2 = vel;
        addEvent(on);

        MidiEventItem off = new MidiEventItem();
        off.trackIndex = trackIndex;
        off.tick = endTick;
        off.status = 0x80 | ch;
        off.data1 = note;
        off.data2 = 0;
        addEvent(off);
        return on;
    }

    public void updateNoteWithDuration(MidiEventItem noteOn, MidiEventItem pairedOff,
            int targetTrack, long newTick, int newChannel, int newPitch, int newVelocity, long newDurationTicks) {
        if (noteOn == null) {
            return;
        }
        int ch = newChannel & 0x0F;
        int note = clamp7(newPitch);
        int vel = Math.max(1, clamp7(newVelocity));
        long startTick = clampTick(newTick);
        long dur = Math.max(0L, newDurationTicks);
        long endTick = clampTick(startTick + dur);
        boolean trackChanged = (noteOn.trackIndex != targetTrack);

        noteOn.tick = startTick;
        noteOn.status = 0x90 | ch;
        noteOn.metaType = 0;
        noteOn.data1 = note;
        noteOn.data2 = vel;
        noteOn.payload = null;
        if (trackChanged) {
            moveEventToTrack(noteOn, targetTrack);
        }

        if (pairedOff != null) {
            boolean isNoteOnZero = ((pairedOff.status & 0xF0) == 0x90);
            pairedOff.tick = endTick;
            pairedOff.status = (isNoteOnZero ? 0x90 : 0x80) | ch;
            pairedOff.metaType = 0;
            pairedOff.data1 = note;
            if (isNoteOnZero) {
                pairedOff.data2 = 0;
            }
            pairedOff.payload = null;
            if (trackChanged || (endTick == startTick && pairedOff.trackIndex != targetTrack)) {
                moveEventToTrack(pairedOff, targetTrack);
            }
            if (endTick == startTick && pairedOff.orderHint <= noteOn.orderHint) {
                pairedOff.orderHint = Math.max(noteOn.orderHint + 1, allocateOrderHint());
            }
        } else {
            MidiEventItem off = new MidiEventItem();
            off.trackIndex = targetTrack;
            off.tick = endTick;
            off.status = 0x80 | ch;
            off.data1 = note;
            off.data2 = 0;
            addEvent(off);
        }
    }

    public long getMaxTick() {
        long max = 0L;
        for (int t = 0; t < tracks.size(); t++) {
            TrackData td = tracks.get(t);
            if (td.endOfTrackTick > max) {
                max = td.endOfTrackTick;
            }
            for (int i = 0; i < td.events.size(); i++) {
                long tk = td.events.get(i).tick;
                if (tk > max) {
                    max = tk;
                }
            }
        }
        return max;
    }

    public String getTrackName(int trackIndex) {
        if (trackIndex < 0 || trackIndex >= tracks.size()) {
            return "Traccia " + trackIndex;
        }
        TrackData td = tracks.get(trackIndex);
        for (int i = 0; i < td.events.size(); i++) {
            MidiEventItem ev = td.events.get(i);
            if (ev.status == 0xFF && ev.metaType == 0x03 && ev.payload != null && ev.payload.length > 0) {
                String name = new String(ev.payload, MIDI_CHARSET).trim();
                if (!name.isEmpty()) {
                    return name;
                }
            }
        }
        return "Traccia " + trackIndex;
    }

    public List<ChannelSummary> analyzeChannels() {
        List<ChannelSummary> list = new ArrayList<ChannelSummary>(16);
        int[] trackHits = new int[16];
        int[] firstTrack = new int[16];
        Arrays.fill(firstTrack, -1);
        for (int ch = 0; ch < 16; ch++) {
            list.add(new ChannelSummary(ch));
        }
        for (int t = 0; t < tracks.size(); t++) {
            TrackData td = tracks.get(t);
            for (int i = 0; i < td.events.size(); i++) {
                MidiEventItem ev = td.events.get(i);
                if (!ev.isChannelEvent()) {
                    continue;
                }
                int ch = ev.getChannel();
                ChannelSummary cs = list.get(ch);
                cs.active = true;
                cs.eventCount++;
                if (firstTrack[ch] < 0) {
                    firstTrack[ch] = t;
                }
                if (t == firstTrack[ch]) {
                    trackHits[ch]++;
                }
                int hi = ev.status & 0xF0;
                if (hi == 0x90 && ev.data2 > 0) {
                    cs.noteCount++;
                } else if (hi == 0xC0 && !cs.hasProgram) {
                    cs.program = ev.data1 & 0x7F;
                    cs.hasProgram = true;
                } else if (hi == 0xB0) {
                    if (ev.data1 == 7 && !cs.hasVolume) {
                        cs.volume = ev.data2 & 0x7F;
                        cs.hasVolume = true;
                    } else if (ev.data1 == 10 && !cs.hasPan) {
                        cs.pan = ev.data2 & 0x7F;
                        cs.hasPan = true;
                    } else if (ev.data1 == 91 && !cs.hasReverb) {
                        cs.reverb = ev.data2 & 0x7F;
                        cs.hasReverb = true;
                    } else if (ev.data1 == 93 && !cs.hasChorus) {
                        cs.chorus = ev.data2 & 0x7F;
                        cs.hasChorus = true;
                    }
                }
            }
        }
        for (int ch = 0; ch < 16; ch++) {
            ChannelSummary cs = list.get(ch);
            cs.primaryTrack = (firstTrack[ch] >= 0) ? firstTrack[ch] : 0;
            if (cs.active && ch != 9 && firstTrack[ch] >= 0 && tracks.size() > 1) {
                String tn = getTrackName(firstTrack[ch]);
                if (!tn.startsWith("Traccia ")) {
                    cs.label = tn;
                }
            }
        }
        return list;
    }

    public void applyChannelSettings(int channel, int program, int volume, int pan, int reverb, int chorus, int transposeDelta) {
        if (channel < 0 || channel > 15 || tracks.isEmpty()) {
            return;
        }
        int targetTrack = findPrimaryTrackForChannel(channel);
        if (program >= 0) {
            setOrInsertProgramChange(targetTrack, channel, clamp7(program));
        }
        if (volume >= 0) {
            setOrInsertInitialCC(targetTrack, channel, 7, clamp7(volume));
        }
        if (pan >= 0) {
            setOrInsertInitialCC(targetTrack, channel, 10, clamp7(pan));
        }
        if (reverb >= 0) {
            setOrInsertInitialCC(targetTrack, channel, 91, clamp7(reverb));
        }
        if (chorus >= 0) {
            setOrInsertInitialCC(targetTrack, channel, 93, clamp7(chorus));
        }

        if (transposeDelta != 0 && channel != 9) {
            for (int t = 0; t < tracks.size(); t++) {
                List<MidiEventItem> evs = tracks.get(t).events;
                for (int i = 0; i < evs.size(); i++) {
                    MidiEventItem ev = evs.get(i);
                    if (ev.isChannelEvent() && ev.getChannel() == channel) {
                        int hi = ev.status & 0xF0;
                        if (hi == 0x80 || hi == 0x90 || hi == 0xA0) {
                            ev.data1 = clamp7(ev.data1 + transposeDelta);
                        }
                    }
                }
            }
        }
    }

    /**
     * Moves all channel events from {@code fromChannel} (0..15) to {@code toChannel} (0..15).
     * When {@code swap} is true, events on {@code toChannel} are simultaneously moved to {@code fromChannel}.
     * Also updates SMF Meta 0x20 (MIDI Channel Prefix) events accordingly.
     *
     * @return number of events updated
     */
    public int remapChannel(int fromChannel, int toChannel, boolean swap) {
        if (fromChannel < 0 || fromChannel > 15 || toChannel < 0 || toChannel > 15 || fromChannel == toChannel) {
            return 0;
        }
        int updated = 0;
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = 0; i < evs.size(); i++) {
                MidiEventItem ev = evs.get(i);
                if (ev.isChannelEvent()) {
                    int ch = ev.getChannel();
                    if (ch == fromChannel) {
                        ev.setChannel(toChannel);
                        updated++;
                    } else if (swap && ch == toChannel) {
                        ev.setChannel(fromChannel);
                        updated++;
                    }
                } else if (ev.status == 0xFF && ev.metaType == 0x20
                        && ev.payload != null && ev.payload.length == 1) {
                    int ch = ev.payload[0] & 0x0F;
                    if (ch == fromChannel) {
                        ev.payload[0] = (byte) toChannel;
                        updated++;
                    } else if (swap && ch == toChannel) {
                        ev.payload[0] = (byte) fromChannel;
                        updated++;
                    }
                }
            }
        }
        return updated;
    }

    public int removeMutedChannels(boolean[] muted, boolean[] solo) {
        boolean anySolo = false;
        if (solo != null) {
            for (int ch = 0; ch < 16 && ch < solo.length; ch++) {
                if (solo[ch]) {
                    anySolo = true;
                    break;
                }
            }
        }
        boolean[] drop = new boolean[16];
        for (int ch = 0; ch < 16; ch++) {
            boolean isSolo = (solo != null && ch < solo.length && solo[ch]);
            boolean isMuted = (muted != null && ch < muted.length && muted[ch]);
            drop[ch] = anySolo ? !isSolo : isMuted;
        }
        int removed = 0;
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = evs.size() - 1; i >= 0; i--) {
                MidiEventItem ev = evs.get(i);
                if (ev.isChannelEvent() && drop[ev.getChannel()]) {
                    evs.remove(i);
                    removed++;
                }
            }
        }
        return removed;
    }

    private int findPrimaryTrackForChannel(int channel) {
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = 0; i < evs.size(); i++) {
                MidiEventItem ev = evs.get(i);
                if (ev.isChannelEvent() && ev.getChannel() == channel) {
                    return t;
                }
            }
        }
        return 0;
    }

    private void setOrInsertProgramChange(int trackIndex, int channel, int program) {
        MidiEventItem firstPc = null;
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = 0; i < evs.size(); i++) {
                MidiEventItem ev = evs.get(i);
                if (ev.isChannelEvent() && ev.getChannel() == channel && (ev.status & 0xF0) == 0xC0) {
                    if (firstPc == null || ev.tick < firstPc.tick) {
                        firstPc = ev;
                    }
                }
            }
        }
        if (firstPc != null) {
            firstPc.data1 = program;
        } else {
            MidiEventItem pc = new MidiEventItem();
            pc.id = allocateEventId();
            pc.trackIndex = trackIndex;
            pc.tick = 0L;
            pc.status = 0xC0 | (channel & 0x0F);
            pc.data1 = program;
            pc.orderHint = 0;
            tracks.get(trackIndex).events.add(0, pc);
        }
    }

    private void setOrInsertInitialCC(int trackIndex, int channel, int ccNum, int value) {
        MidiEventItem firstCc = null;
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = 0; i < evs.size(); i++) {
                MidiEventItem ev = evs.get(i);
                if (ev.isChannelEvent() && ev.getChannel() == channel
                        && (ev.status & 0xF0) == 0xB0 && ev.data1 == ccNum) {
                    if (firstCc == null || ev.tick < firstCc.tick) {
                        firstCc = ev;
                    }
                }
            }
        }
        if (firstCc != null) {
            firstCc.data2 = value;
        } else {
            MidiEventItem cc = new MidiEventItem();
            cc.id = allocateEventId();
            cc.trackIndex = trackIndex;
            cc.tick = 0L;
            cc.status = 0xB0 | (channel & 0x0F);
            cc.data1 = ccNum;
            cc.data2 = value;
            cc.orderHint = 0;
            tracks.get(trackIndex).events.add(0, cc);
        }
    }

    public List<MidiEventItem> getTempoEvents() {
        List<MidiEventItem> list = new ArrayList<MidiEventItem>();
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = 0; i < evs.size(); i++) {
                MidiEventItem ev = evs.get(i);
                if (ev.isTempoEvent()) {
                    list.add(ev);
                }
            }
        }
        Collections.sort(list, new Comparator<MidiEventItem>() {
            @Override
            public int compare(MidiEventItem a, MidiEventItem b) {
                int c = Long.compare(a.tick, b.tick);
                return (c != 0) ? c : Integer.compare(a.orderHint, b.orderHint);
            }
        });
        return list;
    }

    public double getInitialBpm() {
        List<MidiEventItem> tempos = getTempoEvents();
        if (tempos.isEmpty()) {
            return 120.0;
        }
        return tempos.get(0).getTempoBpm();
    }

    public void scaleAllTempos(double factor) {
        if (factor <= 0.0 || tracks.isEmpty()) {
            return;
        }
        List<MidiEventItem> tempos = getTempoEvents();
        if (tempos.isEmpty()) {
            addTempoEvent(0, 0L, 120.0 * factor);
            return;
        }
        for (int i = 0; i < tempos.size(); i++) {
            MidiEventItem ev = tempos.get(i);
            ev.setTempoBpm(ev.getTempoBpm() * factor);
        }
    }

    public MidiEventItem addTempoEvent(int trackIndex, long tick, double bpm) {
        int ti = Math.max(0, Math.min(tracks.size() - 1, trackIndex));
        MidiEventItem ev = new MidiEventItem();
        ev.id = allocateEventId();
        ev.trackIndex = ti;
        ev.tick = clampTick(tick);
        ev.setTempoBpm(bpm);
        ev.orderHint = allocateOrderHint();
        tracks.get(ti).events.add(ev);
        return ev;
    }

    public void addEvent(MidiEventItem ev) {
        if (tracks.isEmpty()) {
            tracks.add(new TrackData());
        }
        int ti = Math.max(0, Math.min(tracks.size() - 1, ev.trackIndex));
        ev.trackIndex = ti;
        ev.tick = clampTick(ev.tick);
        if (ev.id <= 0) {
            ev.id = allocateEventId();
        }
        if (ev.orderHint <= 0) {
            ev.orderHint = allocateOrderHint();
        }
        tracks.get(ti).events.add(ev);
    }

    public boolean removeEvent(MidiEventItem ev) {
        if (ev == null) {
            return false;
        }
        for (int t = 0; t < tracks.size(); t++) {
            if (tracks.get(t).events.remove(ev)) {
                return true;
            }
        }
        return false;
    }

    public void moveEventToTrack(MidiEventItem ev, int newTrackIndex) {
        if (ev == null || tracks.isEmpty()) {
            return;
        }
        int ti = Math.max(0, Math.min(tracks.size() - 1, newTrackIndex));
        if (ev.trackIndex == ti) {
            return;
        }
        removeEvent(ev);
        ev.trackIndex = ti;
        tracks.get(ti).events.add(ev);
    }

    public String formatMeasureBeat(long tick) {
        int ppq = (division > 0 && (division & 0x8000) == 0) ? division : 480;
        int num = 4;
        int den = 4;
        // Find latest Time Signature (FF 58) <= tick
        long bestTsTick = -1L;
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = 0; i < evs.size(); i++) {
                MidiEventItem ev = evs.get(i);
                if (ev.status == 0xFF && ev.metaType == 0x58
                        && ev.payload != null && ev.payload.length >= 2
                        && ev.tick <= tick && ev.tick >= bestTsTick) {
                    bestTsTick = ev.tick;
                    num = Math.max(1, ev.payload[0] & 0xFF);
                    den = 1 << (ev.payload[1] & 0x07);
                }
            }
        }
        long ticksPerBeat = Math.max(1L, Math.round(ppq * (4.0 / den)));
        long ticksPerMeasure = ticksPerBeat * num;
        long measure = (tick / ticksPerMeasure) + 1L;
        long rem = tick % ticksPerMeasure;
        long beat = (rem / ticksPerBeat) + 1L;
        long sub = rem % ticksPerBeat;
        return String.format("%d:%d:%03d", measure, beat, sub);
    }

    // ==================== Chords API ====================

    public enum ChordFormat {
        TEXT_META("Text (FF 01)"),
        LYRIC_META("Lyric (FF 05)"),
        PERCENT_TEXT("% Text (Solton/Tune1000)"),
        WORDBOX_SYSEX("WORDBOX (F0 00 20 24 00 01)"),
        GENERALMUSIC_WX("Generalmusic WX (FF 01)");

        public final String label;

        ChordFormat(String label) {
            this.label = label;
        }
    }

    private static final String[] CHROMATIC_SHARP = {
        "C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"
    };
    private static final String[] CHROMATIC_FLAT = {
        "C", "Db", "D", "Eb", "E", "F", "Gb", "G", "Ab", "A", "Bb", "B"
    };

    public static boolean isWordBoxChordEvent(MidiEventItem ev) {
        return ev != null && ev.status == 0xF0 && ev.payload != null && ev.payload.length >= 6
                && (ev.payload[0] & 0xFF) == 0x00 && (ev.payload[1] & 0xFF) == 0x20
                && (ev.payload[2] & 0xFF) == 0x24 && (ev.payload[3] & 0xFF) == 0x00
                && (ev.payload[4] & 0xFF) == 0x01;
    }

    public boolean isChordEventItem(MidiEventItem ev) {
        if (ev == null) {
            return false;
        }
        if (isWordBoxChordEvent(ev)) {
            return true;
        }
        if (ev.status == 0xFF && (ev.metaType == 0x01 || ev.metaType == 0x05) && ev.payload != null) {
            String trkName = getTrackName(ev.trackIndex);
            return MidiFixer.isChordEvent(trkName, ev.metaType, ev.payload, false);
        }
        return false;
    }

    public static ChordFormat getChordFormat(MidiEventItem ev) {
        if (isWordBoxChordEvent(ev)) {
            return ChordFormat.WORDBOX_SYSEX;
        }
        if (ev != null && ev.status == 0xFF && ev.payload != null) {
            String s = new String(ev.payload, MIDI_CHARSET).trim();
            if (s.startsWith("%")) {
                return ChordFormat.PERCENT_TEXT;
            }
            if (ev.metaType == 0x05) {
                return ChordFormat.LYRIC_META;
            }
        }
        return ChordFormat.TEXT_META;
    }

    public static String getChordText(MidiEventItem ev) {
        if (ev == null || ev.payload == null) {
            return "";
        }
        if (isWordBoxChordEvent(ev)) {
            int end = ev.payload.length;
            if (end > 5 && (ev.payload[end - 1] & 0xFF) == 0xF7) {
                end--;
            }
            return new String(ev.payload, 5, Math.max(0, end - 5), MIDI_CHARSET).trim();
        }
        String raw = new String(ev.payload, MIDI_CHARSET).trim();
        if (raw.startsWith("%")) {
            return raw.substring(1).trim();
        }
        if (raw.startsWith("[") && raw.endsWith("]") && raw.length() >= 3) {
            return raw.substring(1, raw.length() - 1).trim();
        }
        return raw;
    }

    public static void setChordEventData(MidiEventItem ev, String chordText, ChordFormat format) {
        String clean = (chordText == null) ? "" : chordText.trim();
        if (clean.startsWith("[") && clean.endsWith("]") && clean.length() >= 3) {
            clean = clean.substring(1, clean.length() - 1).trim();
        }
        if (format == ChordFormat.WORDBOX_SYSEX) {
            String formatted = MidiFixer.formatChordForOutput(clean, MidiFixer.OutputLyricFormat.WORDBOX);
            byte[] tb = formatted.getBytes(MIDI_CHARSET);
            byte[] pay = new byte[5 + tb.length + 1];
            pay[0] = 0x00;
            pay[1] = 0x20;
            pay[2] = 0x24;
            pay[3] = 0x00;
            pay[4] = 0x01;
            System.arraycopy(tb, 0, pay, 5, tb.length);
            pay[5 + tb.length] = (byte) 0xF7;
            ev.status = 0xF0;
            ev.metaType = 0;
            ev.payload = pay;
        } else if (format == ChordFormat.PERCENT_TEXT) {
            ev.status = 0xFF;
            ev.metaType = 0x01;
            String prefixed = MidiFixer.formatChordForOutput(clean, MidiFixer.OutputLyricFormat.TUNE1000);
            ev.payload = prefixed.getBytes(MIDI_CHARSET);
        } else if (format == ChordFormat.GENERALMUSIC_WX) {
            ev.status = 0xFF;
            ev.metaType = 0x01;
            String formatted = MidiFixer.formatChordForOutput(clean, MidiFixer.OutputLyricFormat.GENERALMUSIC_WX);
            byte[] rawBytes = formatted.getBytes(MIDI_CHARSET);
            if (!formatted.isEmpty() && !MidiFixer.isChordEvent(null, 0x01, rawBytes, false)) {
                rawBytes = ("[" + formatted + "]").getBytes(MIDI_CHARSET);
            }
            ev.payload = rawBytes;
        } else if (format == ChordFormat.LYRIC_META) {
            ev.status = 0xFF;
            ev.metaType = 0x05;
            String encoded = clean.isEmpty() ? "" : ("[" + clean + "]");
            ev.payload = encoded.getBytes(MIDI_CHARSET);
        } else {
            ev.status = 0xFF;
            ev.metaType = 0x01;
            byte[] rawBytes = clean.getBytes(MIDI_CHARSET);
            if (!clean.isEmpty() && !MidiFixer.isChordEvent(null, 0x01, rawBytes, false)) {
                rawBytes = ("[" + clean + "]").getBytes(MIDI_CHARSET);
            }
            ev.payload = rawBytes;
        }
    }

    public List<MidiEventItem> getChordEvents() {
        List<MidiEventItem> list = new ArrayList<MidiEventItem>();
        for (int t = 0; t < tracks.size(); t++) {
            List<MidiEventItem> evs = tracks.get(t).events;
            for (int i = 0; i < evs.size(); i++) {
                MidiEventItem ev = evs.get(i);
                if (isChordEventItem(ev)) {
                    list.add(ev);
                }
            }
        }
        Collections.sort(list, new Comparator<MidiEventItem>() {
            @Override
            public int compare(MidiEventItem a, MidiEventItem b) {
                int c = Long.compare(a.tick, b.tick);
                if (c != 0) return c;
                c = Integer.compare(a.trackIndex, b.trackIndex);
                return (c != 0) ? c : Integer.compare(a.orderHint, b.orderHint);
            }
        });
        return list;
    }

    public MidiEventItem addChordEvent(int trackIndex, long tick, String chordText, ChordFormat format) {
        MidiEventItem ev = new MidiEventItem();
        ev.id = allocateEventId();
        ev.trackIndex = Math.max(0, Math.min(tracks.size() - 1, trackIndex));
        ev.tick = clampTick(tick);
        ev.orderHint = allocateOrderHint();
        setChordEventData(ev, chordText, format);
        tracks.get(ev.trackIndex).events.add(ev);
        return ev;
    }

    public int transposeAllChords(int semitones, boolean preferFlats) {
        if (semitones == 0) {
            return 0;
        }
        List<MidiEventItem> chords = getChordEvents();
        int changed = 0;
        for (int i = 0; i < chords.size(); i++) {
            MidiEventItem ev = chords.get(i);
            ChordFormat fmt = getChordFormat(ev);
            String cur = getChordText(ev);
            String next = transposeChordSymbol(cur, semitones, preferFlats);
            if (!next.equals(cur)) {
                setChordEventData(ev, next, fmt);
                changed++;
            }
        }
        return changed;
    }

    public int convertAllChordsFormat(ChordFormat targetFormat) {
        List<MidiEventItem> chords = getChordEvents();
        for (int i = 0; i < chords.size(); i++) {
            MidiEventItem ev = chords.get(i);
            String cur = getChordText(ev);
            String converted = cur;
            if (targetFormat == ChordFormat.TEXT_META || targetFormat == ChordFormat.LYRIC_META) {
                converted = MidiFixer.formatChordForOutput(cur, MidiFixer.OutputLyricFormat.TEXT);
            }
            setChordEventData(ev, converted, targetFormat);
        }
        return chords.size();
    }

    public static boolean isNoChordSymbol(String chord) {
        if (chord == null) {
            return false;
        }
        String c = chord.trim();
        if (c.startsWith("[") && c.endsWith("]") && c.length() >= 3) {
            c = c.substring(1, c.length() - 1).trim();
        }
        if (c.startsWith("%")) {
            c = c.substring(1).trim();
        }
        return c.equalsIgnoreCase("NoChords") || c.equalsIgnoreCase("NoChord")
                || c.equalsIgnoreCase("N.C.") || c.equalsIgnoreCase("NC");
    }

    public static String transposeChordSymbol(String chord, int semitones, boolean preferFlats) {
        if (chord == null || chord.isEmpty() || semitones == 0 || isNoChordSymbol(chord)) {
            return (chord == null) ? "" : chord;
        }
        int s = ((semitones % 12) + 12) % 12;
        if (s == 0) {
            return chord;
        }
        // Preserve optional leading/trailing brackets like [Am7] or (C/G)
        String prefix = "";
        String suffix = "";
        String core = chord.trim();
        if (core.startsWith("[") && core.endsWith("]") && core.length() >= 3) {
            prefix = "[";
            suffix = "]";
            core = core.substring(1, core.length() - 1).trim();
        } else if (core.startsWith("(") && core.endsWith(")") && core.length() >= 3) {
            prefix = "(";
            suffix = ")";
            core = core.substring(1, core.length() - 1).trim();
        }
        int slash = core.lastIndexOf('/');
        if (slash > 0 && slash < core.length() - 1) {
            String mainPart = transposeSingleRoot(core.substring(0, slash), s, preferFlats);
            String bassPart = transposeSingleRoot(core.substring(slash + 1), s, preferFlats);
            return prefix + mainPart + "/" + bassPart + suffix;
        }
        return prefix + transposeSingleRoot(core, s, preferFlats) + suffix;
    }

    // ==================== Grid Snap, Time Signatures & Bar-Based Chord Sheet ====================

    public enum GridDivision {
        WHOLE("1/1 (Misura)", 1),
        HALF("1/2", 2),
        DOTTED_QUARTER("3/8 (Movimento 6/8, 9/8, 12/8)", 3),
        HALF_TRIPLET("1/2T (Terzina 1/2)", 3),
        QUARTER("1/4 (Beat)", 4),
        QUARTER_TRIPLET("1/4T (Terzina 1/4)", 6),
        EIGHTH("1/8", 8),
        EIGHTH_TRIPLET("1/8T (Terzina 1/8)", 12),
        SIXTEENTH("1/16", 16),
        SIXTEENTH_TRIPLET("1/16T (Terzina 1/16)", 24);

        public final String label;
        public final int denominator;

        GridDivision(String label, int denominator) {
            this.label = label;
            this.denominator = denominator;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public static final class MeasureInfo {
        public final int measureNumber; // 1-based
        public final long startTick;
        public final long lengthTicks;
        public final int numerator;
        public final int denominator;
        public final long beatTicks;

        public MeasureInfo(int measureNumber, long startTick, long lengthTicks, int numerator, int denominator, long beatTicks) {
            this.measureNumber = measureNumber;
            this.startTick = startTick;
            this.lengthTicks = lengthTicks;
            this.numerator = numerator;
            this.denominator = denominator;
            this.beatTicks = beatTicks;
        }

        public long endTick() {
            return startTick + lengthTicks;
        }

        public boolean isCompoundMeter() {
            return denominator == 8 && numerator >= 6 && (numerator % 3) == 0;
        }

        public int effectiveBeatCount() {
            long byLen = (lengthTicks + beatTicks - 1L) / Math.max(1L, beatTicks);
            return (int) Math.max(1L, Math.min((long) numerator, byLen));
        }
    }

    public static final class TimeSigMap {
        private final int ppq;
        private final List<long[]> changes = new ArrayList<long[]>(); // [tick, num, den]

        public TimeSigMap(int ppq, List<MidiEventItem> allEvents) {
            this.ppq = (ppq > 0 && (ppq & 0x8000) == 0) ? ppq : 480;
            List<MidiEventItem> tsEvents = new ArrayList<MidiEventItem>();
            if (allEvents != null) {
                for (int i = 0; i < allEvents.size(); i++) {
                    MidiEventItem ev = allEvents.get(i);
                    if (ev.status == 0xFF && ev.metaType == 0x58 && ev.payload != null && ev.payload.length >= 2) {
                        tsEvents.add(ev);
                    }
                }
            }
            Collections.sort(tsEvents, new Comparator<MidiEventItem>() {
                @Override
                public int compare(MidiEventItem a, MidiEventItem b) {
                    int c = Long.compare(a.tick, b.tick);
                    return (c != 0) ? c : Integer.compare(a.orderHint, b.orderHint);
                }
            });
            for (int i = 0; i < tsEvents.size(); i++) {
                MidiEventItem ev = tsEvents.get(i);
                int num = Math.max(1, ev.payload[0] & 0xFF);
                int denPow = Math.min(6, ev.payload[1] & 0xFF);
                int den = 1 << denPow;
                if (!changes.isEmpty() && changes.get(changes.size() - 1)[0] == ev.tick) {
                    changes.set(changes.size() - 1, new long[]{ev.tick, num, den});
                } else {
                    changes.add(new long[]{ev.tick, num, den});
                }
            }
            if (changes.isEmpty() || changes.get(0)[0] > 0L) {
                changes.add(0, new long[]{0L, 4L, 4L});
            }
        }

        public int getPpq() {
            return ppq;
        }

        private long[] sigAtTick(long tick) {
            long[] cur = changes.get(0);
            for (int i = 1; i < changes.size(); i++) {
                if (changes.get(i)[0] <= tick) {
                    cur = changes.get(i);
                } else {
                    break;
                }
            }
            return cur;
        }

        private long nextChangeTickAfter(long tick) {
            for (int i = 0; i < changes.size(); i++) {
                if (changes.get(i)[0] > tick) {
                    return changes.get(i)[0];
                }
            }
            return -1L;
        }

        private MeasureInfo buildMeasure(int measureNumber, long curTick) {
            long[] sig = sigAtTick(curTick);
            int num = (int) sig[1];
            int den = (int) sig[2];
            long beatTicks = Math.max(1L, Math.round((ppq * 4.0) / den));
            long lenTicks = Math.max(1L, Math.round((ppq * 4.0 * num) / den));
            long nextChange = nextChangeTickAfter(curTick);
            if (nextChange > curTick && nextChange < curTick + lenTicks) {
                lenTicks = nextChange - curTick;
            }
            return new MeasureInfo(measureNumber, curTick, lenTicks, num, den, beatTicks);
        }

        public MeasureInfo getMeasure(int measureNumber) {
            int target = Math.max(1, measureNumber);
            long curTick = 0L;
            int m = 1;
            while (true) {
                MeasureInfo mi = buildMeasure(m, curTick);
                if (m == target) {
                    return mi;
                }
                curTick += mi.lengthTicks;
                m++;
            }
        }

        public MeasureInfo getMeasureAtTick(long tick) {
            long t = Math.max(0L, tick);
            long curTick = 0L;
            int m = 1;
            while (true) {
                MeasureInfo mi = buildMeasure(m, curTick);
                if (t < curTick + mi.lengthTicks) {
                    return mi;
                }
                curTick += mi.lengthTicks;
                m++;
            }
        }

        public List<MeasureInfo> getMeasuresUpToTick(long maxTick) {
            List<MeasureInfo> list = new ArrayList<MeasureInfo>();
            long limit = Math.max(0L, maxTick);
            long curTick = 0L;
            int m = 1;
            while (curTick <= limit || list.isEmpty()) {
                MeasureInfo mi = buildMeasure(m, curTick);
                list.add(mi);
                curTick += mi.lengthTicks;
                m++;
                if (m > 10000) {
                    break;
                }
            }
            return list;
        }

        public double gridStepTicksExact(GridDivision grid, MeasureInfo mi) {
            if (grid == null || grid == GridDivision.QUARTER) {
                return Math.max(1.0, (double) ppq);
            }
            switch (grid) {
                case WHOLE: return (mi != null) ? (double) mi.lengthTicks : Math.max(1.0, ppq * 4.0);
                case HALF: return Math.max(1.0, ppq * 2.0);
                case DOTTED_QUARTER: return Math.max(1.0, ppq * 1.5);
                case HALF_TRIPLET: return Math.max(1.0, (ppq * 4.0) / 3.0);
                case QUARTER_TRIPLET: return Math.max(1.0, (ppq * 2.0) / 3.0);
                case EIGHTH: return Math.max(1.0, ppq / 2.0);
                case EIGHTH_TRIPLET: return Math.max(1.0, ppq / 3.0);
                case SIXTEENTH: return Math.max(1.0, ppq / 4.0);
                case SIXTEENTH_TRIPLET: return Math.max(1.0, ppq / 6.0);
                default: return Math.max(1.0, (double) ppq);
            }
        }

        public long gridStepTicks(GridDivision grid, MeasureInfo mi) {
            return Math.max(1L, Math.round(gridStepTicksExact(grid, mi)));
        }

        public long snapTickToGrid(long tick, GridDivision grid) {
            long t = Math.max(0L, tick);
            MeasureInfo mi = getMeasureAtTick(t);
            double step = gridStepTicksExact(grid, mi);
            long offset = t - mi.startTick;
            long slotIdx = Math.round((double) offset / step);
            long snappedOffset = Math.round(slotIdx * step);
            if (snappedOffset >= mi.lengthTicks
                    || (mi.lengthTicks - offset) < Math.abs(offset - snappedOffset)) {
                return mi.endTick();
            }
            return mi.startTick + Math.max(0L, snappedOffset);
        }

        public String formatMeasureBeat(long tick) {
            MeasureInfo mi = getMeasureAtTick(tick);
            long off = Math.max(0L, tick - mi.startTick);
            int beat = (int) (off / mi.beatTicks) + 1;
            long rem = off % mi.beatTicks;
            return mi.measureNumber + ":" + beat + ":" + String.format(java.util.Locale.US, "%03d", rem);
        }
    }

    public TimeSigMap buildTimeSigMap() {
        return new TimeSigMap(division, getAllEvents());
    }

    public int quantizeAllChords(GridDivision grid) {
        if (grid == null) {
            return 0;
        }
        TimeSigMap tsm = buildTimeSigMap();
        List<MidiEventItem> chords = getChordEvents();
        int moved = 0;
        for (int i = 0; i < chords.size(); i++) {
            MidiEventItem ev = chords.get(i);
            long snapped = tsm.snapTickToGrid(ev.tick, grid);
            if (snapped != ev.tick) {
                ev.tick = snapped;
                moved++;
            }
        }
        return moved;
    }

    public static final class ChordSheetImportResult {
        public final int measuresParsed;
        public final int chordsAdded;

        public ChordSheetImportResult(int measuresParsed, int chordsAdded) {
            this.measuresParsed = measuresParsed;
            this.chordsAdded = chordsAdded;
        }
    }

    /**
     * Parses a bar-delimited chord sheet where '|' separates measures and the number of
     * tokens inside a measure determines beat placement, e.g.:
     *   | Cm Fm | G7 Cm Fm D7 | |
     * Measure 1: Cm (beat 1), Fm (beat 3 in 4/4)
     * Measure 2: G7, Cm, Fm, D7 (each 1/4)
     * Measure 3: empty (no chords)
     * Also supports "NoChords" / "N.C." and "-" or "." as beat-skip placeholders.
     */
    public ChordSheetImportResult importChordSheet(String sheetText, int startMeasure,
            ChordFormat format, int targetTrack, boolean replaceExisting) {
        if (sheetText == null || sheetText.trim().isEmpty()) {
            return new ChordSheetImportResult(0, 0);
        }
        List<String> rawMeasures = new ArrayList<String>();
        String[] lines = sheetText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (int li = 0; li < lines.length; li++) {
            String line = lines[li].trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                continue;
            }
            if (line.indexOf('|') < 0) {
                rawMeasures.add(line);
                continue;
            }
            String[] parts = line.split("\\|", -1);
            int start = (parts.length > 0 && parts[0].trim().isEmpty()) ? 1 : 0;
            int end = (parts.length > start && parts[parts.length - 1].trim().isEmpty())
                    ? parts.length - 1 : parts.length;
            for (int pi = start; pi < end; pi++) {
                rawMeasures.add(parts[pi]);
            }
        }
        if (rawMeasures.isEmpty()) {
            return new ChordSheetImportResult(0, 0);
        }
        if (replaceExisting) {
            List<MidiEventItem> existing = getChordEvents();
            for (int i = 0; i < existing.size(); i++) {
                removeEvent(existing.get(i));
            }
        }

        TimeSigMap tsm = buildTimeSigMap();
        int mNum = Math.max(1, startMeasure);
        int trk = Math.max(0, Math.min(tracks.size() - 1, targetTrack));
        ChordFormat fmt = (format != null) ? format : ChordFormat.TEXT_META;
        int added = 0;

        for (int i = 0; i < rawMeasures.size(); i++) {
            MeasureInfo mi = tsm.getMeasure(mNum + i);
            String cell = rawMeasures.get(i).trim();
            if (cell.isEmpty()) {
                continue;
            }
            String[] tokens = cell.split("\\s+");
            int n = tokens.length;
            for (int ti = 0; ti < n; ti++) {
                String tok = tokens[ti].trim();
                if (tok.isEmpty() || tok.equals("-") || tok.equals(".")) {
                    continue;
                }
                String decoded = decodeChordSheetToken(tok).trim();
                if (decoded.isEmpty()) {
                    continue;
                }
                long tick = mi.startTick + Math.round((mi.lengthTicks * (double) ti) / (double) n);
                addChordEvent(trk, tick, decoded, fmt);
                added++;
            }
        }
        return new ChordSheetImportResult(rawMeasures.size(), added);
    }

    /**
     * Exports all chord events in the model into the bar-delimited '| ... |' chord sheet format.
     */
    public String exportChordSheet(int barsPerLine) {
        int bpl = Math.max(1, barsPerLine);
        TimeSigMap tsm = buildTimeSigMap();
        List<MidiEventItem> chords = getChordEvents();
        if (chords.isEmpty()) {
            return "|  |";
        }
        int lastMeasure = 1;
        java.util.Map<Integer, List<MidiEventItem>> byMeasure = new java.util.HashMap<Integer, List<MidiEventItem>>();
        for (int i = 0; i < chords.size(); i++) {
            MidiEventItem ev = chords.get(i);
            MeasureInfo mi = tsm.getMeasureAtTick(ev.tick);
            if (mi.measureNumber > lastMeasure) {
                lastMeasure = mi.measureNumber;
            }
            List<MidiEventItem> bucket = byMeasure.get(Integer.valueOf(mi.measureNumber));
            if (bucket == null) {
                bucket = new ArrayList<MidiEventItem>();
                byMeasure.put(Integer.valueOf(mi.measureNumber), bucket);
            }
            bucket.add(ev);
        }

        long tol = Math.max(2L, tsm.getPpq() / 48L);
        StringBuilder sb = new StringBuilder();
        for (int m = 1; m <= lastMeasure; m++) {
            if ((m - 1) % bpl == 0) {
                if (m > 1) {
                    sb.append("\n");
                }
                sb.append("|");
            }
            List<MidiEventItem> bucket = byMeasure.get(Integer.valueOf(m));
            if (bucket == null || bucket.isEmpty()) {
                sb.append("  |");
                continue;
            }
            MeasureInfo mi = tsm.getMeasure(m);
            int[] candidateSlots = buildCandidateSlots(mi);
            String cellStr = formatMeasureChordsForSheet(mi, bucket, candidateSlots, tol);
            sb.append(" ").append(cellStr).append(" |");
        }
        return sb.toString();
    }

    private static int[] buildCandidateSlots(MeasureInfo mi) {
        java.util.TreeSet<Integer> set = new java.util.TreeSet<Integer>();
        int[] base = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 16, 18, 24};
        for (int i = 0; i < base.length; i++) {
            set.add(Integer.valueOf(base[i]));
        }
        if (mi != null && mi.numerator > 0) {
            for (int mult = 1; mult <= 4; mult++) {
                int v = mi.numerator * mult;
                if (v >= 1 && v <= 48) {
                    set.add(Integer.valueOf(v));
                }
            }
        }
        int[] out = new int[set.size()];
        int idx = 0;
        for (Integer v : set) {
            out[idx++] = v.intValue();
        }
        return out;
    }

    private static String formatMeasureChordsForSheet(MeasureInfo mi, List<MidiEventItem> bucket,
            int[] candidateSlots, long tol) {
        // Try smallest equal subdivision where each chord lands uniquely on a slot
        for (int ci = 0; ci < candidateSlots.length; ci++) {
            int n = candidateSlots[ci];
            if (n < bucket.size()) {
                continue;
            }
            String[] slots = new String[n];
            boolean ok = true;
            for (int i = 0; i < bucket.size(); i++) {
                MidiEventItem ev = bucket.get(i);
                long off = Math.max(0L, ev.tick - mi.startTick);
                double exactSlot = (off * (double) n) / (double) mi.lengthTicks;
                int slotIdx = (int) Math.round(exactSlot);
                if (slotIdx < 0 || slotIdx >= n) {
                    ok = false;
                    break;
                }
                long expectedOff = Math.round((mi.lengthTicks * (double) slotIdx) / (double) n);
                if (Math.abs(off - expectedOff) > tol || slots[slotIdx] != null) {
                    ok = false;
                    break;
                }
                String txt = getChordText(ev);
                slots[slotIdx] = txt.isEmpty() ? "NoChords" : encodeChordSheetToken(txt);
            }
            if (ok) {
                StringBuilder out = new StringBuilder();
                for (int si = 0; si < n; si++) {
                    if (si > 0) out.append(' ');
                    out.append(slots[si] != null ? slots[si] : "-");
                }
                return out.toString();
            }
        }
        // Fallback: emit tokens in chronological order
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < bucket.size(); i++) {
            if (i > 0) out.append(' ');
            String txt = getChordText(bucket.get(i));
            out.append(txt.isEmpty() ? "NoChords" : encodeChordSheetToken(txt));
        }
        return out.toString();
    }

    private static String encodeChordSheetToken(String txt) {
        StringBuilder sb = new StringBuilder(txt.length());
        for (int i = 0; i < txt.length(); i++) {
            char c = txt.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == '_') {
                sb.append("\\_");
            } else if (c == ' ') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String decodeChordSheetToken(String tok) {
        StringBuilder sb = new StringBuilder(tok.length());
        for (int i = 0; i < tok.length(); i++) {
            char c = tok.charAt(i);
            if (c == '\\' && i + 1 < tok.length()) {
                sb.append(tok.charAt(i + 1));
                i++;
            } else if (c == '_') {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String transposeSingleRoot(String part, int semitonesMod12, boolean preferFlats) {
        if (part == null || part.isEmpty()) {
            return "";
        }
        char c0 = Character.toUpperCase(part.charAt(0));
        int base;
        switch (c0) {
            case 'C': base = 0; break;
            case 'D': base = 2; break;
            case 'E': base = 4; break;
            case 'F': base = 5; break;
            case 'G': base = 7; break;
            case 'A': base = 9; break;
            case 'B': base = 11; break;
            default: return part;
        }
        int consumed = 1;
        if (part.length() >= 2) {
            char acc = part.charAt(1);
            if (acc == '#') {
                base = (base + 1) % 12;
                consumed = 2;
            } else if (acc == 'b') {
                base = (base + 11) % 12;
                consumed = 2;
            }
        }
        int transposed = (base + semitonesMod12) % 12;
        String newRoot = preferFlats ? CHROMATIC_FLAT[transposed] : CHROMATIC_SHARP[transposed];
        return newRoot + part.substring(consumed);
    }

    // ==================== Parsing ====================

    public static MidiEditorModel parse(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length < 14) {
            throw new IllegalArgumentException("File MIDI non valido o troppo corto.");
        }
        MidiEditorModel model = new MidiEditorModel();
        byte[] smf = rawBytes;

        // Check RIFF-MIDI wrapper ("RIFF" ... "RMID" ... "data" <size> <MThd...>)
        if (rawBytes.length >= 28
                && rawBytes[0] == 'R' && rawBytes[1] == 'I' && rawBytes[2] == 'F' && rawBytes[3] == 'F'
                && rawBytes[8] == 'R' && rawBytes[9] == 'M' && rawBytes[10] == 'I' && rawBytes[11] == 'D') {
            int p = 12;
            while (p + 8 <= rawBytes.length) {
                int cLen = readInt32LE(rawBytes, p + 4);
                if (cLen < 0 || p + 8L + cLen > rawBytes.length) {
                    break;
                }
                if (rawBytes[p] == 'd' && rawBytes[p + 1] == 'a' && rawBytes[p + 2] == 't' && rawBytes[p + 3] == 'a') {
                    int smfStart = p + 8;
                    int smfEnd = smfStart + cLen;
                    model.riffMidi = true;
                    model.riffPrefix = Arrays.copyOfRange(rawBytes, 0, smfStart);
                    int afterData = smfEnd + (cLen & 1);
                    if (afterData < rawBytes.length) {
                        model.riffSuffix = Arrays.copyOfRange(rawBytes, afterData, rawBytes.length);
                    } else {
                        model.riffSuffix = new byte[0];
                    }
                    smf = Arrays.copyOfRange(rawBytes, smfStart, smfEnd);
                    break;
                }
                p += 8 + cLen + (cLen & 1);
            }
        }

        if (smf.length < 14 || smf[0] != 'M' || smf[1] != 'T' || smf[2] != 'h' || smf[3] != 'd') {
            throw new IllegalArgumentException("Header MThd mancante.");
        }
        int headerLen = readInt32BE(smf, 4);
        if (headerLen < 6 || 8 + headerLen > smf.length) {
            throw new IllegalArgumentException("Header MThd non valido.");
        }
        model.smfFormat = readUint16BE(smf, 8);
        int declaredTracks = readUint16BE(smf, 10);
        model.division = readUint16BE(smf, 12);

        int pos = 8 + headerLen;
        int trackIdx = 0;
        while (pos + 8 <= smf.length) {
            boolean isMTrk = (smf[pos] == 'M' && smf[pos + 1] == 'T' && smf[pos + 2] == 'r' && smf[pos + 3] == 'k');
            int chunkLen = readInt32BE(smf, pos + 4);
            if (!isMTrk) {
                if (chunkLen >= 0 && pos + 8L + chunkLen <= smf.length) {
                    model.chunkOrder.add(Arrays.copyOfRange(smf, pos, pos + 8 + chunkLen));
                    pos += 8 + chunkLen;
                    continue;
                }
                model.trailingAfterTracks = Arrays.copyOfRange(smf, pos, smf.length);
                pos = smf.length;
                break;
            }
            if (chunkLen < 0 || pos + 8L + chunkLen > smf.length) {
                chunkLen = Math.max(0, smf.length - (pos + 8));
            }
            TrackData td = parseTrack(model, smf, pos + 8, pos + 8 + chunkLen, trackIdx);
            model.tracks.add(td);
            model.chunkOrder.add(td);
            trackIdx++;
            pos += 8 + chunkLen;
        }
        if (pos < smf.length) {
            model.trailingAfterTracks = Arrays.copyOfRange(smf, pos, smf.length);
        }
        if (model.tracks.isEmpty()) {
            TrackData empty = new TrackData();
            model.tracks.add(empty);
            model.chunkOrder.add(empty);
        }
        return model;
    }

    private static TrackData parseTrack(MidiEditorModel model, byte[] data, int start, int end, int trackIdx) {
        TrackData td = new TrackData();
        int pos = start;
        long absTick = 0L;
        int runningStatus = 0;
        while (pos < end) {
            long[] vlq = readVlq(data, pos, end);
            if (vlq == null) {
                break;
            }
            absTick += vlq[0];
            pos = (int) vlq[1];
            if (pos >= end) {
                break;
            }
            int b = data[pos] & 0xFF;
            if (b == 0xFF) {
                if (pos + 2 > end) {
                    break;
                }
                int metaType = data[pos + 1] & 0xFF;
                long[] lenRes = readVlq(data, pos + 2, end);
                if (lenRes == null) {
                    break;
                }
                int len = (int) lenRes[0];
                int pStart = (int) lenRes[1];
                if (len < 0 || pStart + len > end) {
                    break;
                }
                if (metaType == 0x2F) {
                    td.endOfTrackTick = Math.max(td.endOfTrackTick, absTick);
                    pos = pStart + len;
                    break;
                }
                MidiEventItem ev = new MidiEventItem();
                ev.id = model.allocateEventId();
                ev.trackIndex = trackIdx;
                ev.tick = absTick;
                ev.status = 0xFF;
                ev.metaType = metaType;
                ev.payload = Arrays.copyOfRange(data, pStart, pStart + len);
                ev.orderHint = model.allocateOrderHint();
                td.events.add(ev);
                pos = pStart + len;
            } else if (b == 0xF0 || b == 0xF7) {
                runningStatus = 0;
                long[] lenRes = readVlq(data, pos + 1, end);
                if (lenRes == null) {
                    break;
                }
                int len = (int) lenRes[0];
                int pStart = (int) lenRes[1];
                if (len < 0 || pStart + len > end) {
                    break;
                }
                MidiEventItem ev = new MidiEventItem();
                ev.id = model.allocateEventId();
                ev.trackIndex = trackIdx;
                ev.tick = absTick;
                ev.status = b;
                ev.payload = Arrays.copyOfRange(data, pStart, pStart + len);
                ev.orderHint = model.allocateOrderHint();
                td.events.add(ev);
                pos = pStart + len;
            } else if (b >= 0x80 && b <= 0xEF) {
                runningStatus = b;
                int dataBytes = (b >= 0xC0 && b <= 0xDF) ? 1 : 2;
                if (pos + 1 + dataBytes > end) {
                    break;
                }
                MidiEventItem ev = new MidiEventItem();
                ev.id = model.allocateEventId();
                ev.trackIndex = trackIdx;
                ev.tick = absTick;
                ev.status = b;
                ev.data1 = data[pos + 1] & 0x7F;
                ev.data2 = (dataBytes == 2) ? (data[pos + 2] & 0x7F) : 0;
                ev.orderHint = model.allocateOrderHint();
                td.events.add(ev);
                pos += 1 + dataBytes;
            } else if (b < 0x80) {
                if (runningStatus < 0x80 || runningStatus > 0xEF) {
                    break;
                }
                int dataBytes = (runningStatus >= 0xC0 && runningStatus <= 0xDF) ? 1 : 2;
                if (pos + dataBytes > end) {
                    break;
                }
                MidiEventItem ev = new MidiEventItem();
                ev.id = model.allocateEventId();
                ev.trackIndex = trackIdx;
                ev.tick = absTick;
                ev.status = runningStatus;
                ev.data1 = data[pos] & 0x7F;
                ev.data2 = (dataBytes == 2) ? (data[pos + 1] & 0x7F) : 0;
                ev.orderHint = model.allocateOrderHint();
                td.events.add(ev);
                pos += dataBytes;
            } else {
                break;
            }
        }
        td.endOfTrackTick = Math.max(td.endOfTrackTick, absTick);
        return td;
    }

    // ==================== Serialization ====================

    public byte[] toSmfBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        int nTracks = tracks.size();
        int outFormat = (nTracks <= 1 && smfFormat == 1) ? 0 : smfFormat;

        // MThd
        out.write('M'); out.write('T'); out.write('h'); out.write('d');
        writeInt32BE(out, 6);
        writeUint16BE(out, outFormat);
        writeUint16BE(out, nTracks);
        writeUint16BE(out, division);

        if (!chunkOrder.isEmpty()) {
            for (int i = 0; i < chunkOrder.size(); i++) {
                Object entry = chunkOrder.get(i);
                if (entry instanceof TrackData) {
                    byte[] trkBytes = serializeTrack((TrackData) entry);
                    out.write('M'); out.write('T'); out.write('r'); out.write('k');
                    writeInt32BE(out, trkBytes.length);
                    out.write(trkBytes, 0, trkBytes.length);
                } else if (entry instanceof byte[]) {
                    byte[] rawChunk = (byte[]) entry;
                    out.write(rawChunk, 0, rawChunk.length);
                }
            }
        } else {
            for (int t = 0; t < nTracks; t++) {
                byte[] trkBytes = serializeTrack(tracks.get(t));
                out.write('M'); out.write('T'); out.write('r'); out.write('k');
                writeInt32BE(out, trkBytes.length);
                out.write(trkBytes, 0, trkBytes.length);
            }
        }
        if (trailingAfterTracks != null && trailingAfterTracks.length > 0) {
            out.write(trailingAfterTracks, 0, trailingAfterTracks.length);
        }
        return out.toByteArray();
    }

    public byte[] toFileBytes() {
        byte[] smf = toSmfBytes();
        if (!riffMidi || riffPrefix == null || riffPrefix.length < 20) {
            return smf;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(riffPrefix.length + smf.length + 16);
        // Copy prefix up to data size field (last 4 bytes of riffPrefix)
        out.write(riffPrefix, 0, riffPrefix.length - 4);
        writeInt32LE(out, smf.length);
        out.write(smf, 0, smf.length);
        if ((smf.length & 1) != 0) {
            out.write(0);
        }
        if (riffSuffix != null && riffSuffix.length > 0) {
            out.write(riffSuffix, 0, riffSuffix.length);
        }
        byte[] full = out.toByteArray();
        // Update RIFF chunk size at offset 4 (total length - 8)
        int riffSize = full.length - 8;
        full[4] = (byte) (riffSize & 0xFF);
        full[5] = (byte) ((riffSize >> 8) & 0xFF);
        full[6] = (byte) ((riffSize >> 16) & 0xFF);
        full[7] = (byte) ((riffSize >> 24) & 0xFF);
        return full;
    }

    private static byte[] serializeTrack(TrackData td) {
        List<MidiEventItem> sorted = new ArrayList<MidiEventItem>(td.events);
        Collections.sort(sorted, new Comparator<MidiEventItem>() {
            @Override
            public int compare(MidiEventItem a, MidiEventItem b) {
                int c = Long.compare(a.tick, b.tick);
                if (c != 0) return c;
                return Integer.compare(a.orderHint, b.orderHint);
            }
        });
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        long prevTick = 0L;
        for (int i = 0; i < sorted.size(); i++) {
            MidiEventItem ev = sorted.get(i);
            long tk = Math.max(0L, ev.tick);
            long delta = Math.max(0L, tk - prevTick);
            if (delta > 0x0FFFFFFFL) {
                delta = 0x0FFFFFFFL;
            }
            prevTick += delta;
            writeVlq(out, delta);
            if (ev.status == 0xFF) {
                byte[] pay = (ev.payload == null) ? new byte[0] : ev.payload;
                out.write(0xFF);
                out.write(ev.metaType & 0x7F);
                writeVlq(out, pay.length);
                out.write(pay, 0, pay.length);
            } else if (ev.status == 0xF0 || ev.status == 0xF7) {
                byte[] pay = (ev.payload == null) ? new byte[0] : ev.payload;
                out.write(ev.status);
                writeVlq(out, pay.length);
                out.write(pay, 0, pay.length);
            } else if (ev.isChannelEvent()) {
                out.write(ev.status & 0xFF);
                int hi = ev.status & 0xF0;
                out.write(ev.data1 & 0x7F);
                if (hi != 0xC0 && hi != 0xD0) {
                    out.write(ev.data2 & 0x7F);
                }
            }
        }
        long eotTick = Math.max(prevTick, Math.max(0L, td.endOfTrackTick));
        long eotDelta = Math.min(0x0FFFFFFFL, Math.max(0L, eotTick - prevTick));
        writeVlq(out, eotDelta);
        out.write(0xFF);
        out.write(0x2F);
        out.write(0x00);
        return out.toByteArray();
    }

    // ==================== Formatting & Helpers ====================

    public static String formatNoteName(int note) {
        int n = clamp7(note);
        int oct = (n / 12) - 1;
        return NOTE_NAMES[n % 12] + oct;
    }

    public static String metaTypeName(int metaType) {
        switch (metaType) {
            case 0x00: return "Sequence Number";
            case 0x01: return "Text";
            case 0x02: return "Copyright";
            case 0x03: return "Track Name";
            case 0x04: return "Instrument";
            case 0x05: return "Lyric";
            case 0x06: return "Marker";
            case 0x07: return "Cue Point";
            case 0x20: return "Channel Prefix";
            case 0x21: return "MIDI Port";
            case 0x2F: return "End of Track";
            case 0x51: return "Set Tempo";
            case 0x54: return "SMPTE Offset";
            case 0x58: return "Time Signature";
            case 0x59: return "Key Signature";
            case 0x7F: return "Sequencer Specific";
            default: return String.format("Meta 0x%02X", metaType);
        }
    }

    public static String ccName(int cc) {
        switch (cc) {
            case 0: return "Bank Select MSB";
            case 1: return "Modulation";
            case 5: return "Portamento Time";
            case 6: return "Data Entry MSB";
            case 7: return "Volume";
            case 10: return "Pan";
            case 11: return "Expression";
            case 31: return "WORDBOX/Solton Highlight";
            case 32: return "Bank Select LSB";
            case 64: return "Sustain Pedal";
            case 65: return "Portamento";
            case 66: return "Sostenuto";
            case 67: return "Soft Pedal";
            case 71: return "Resonance";
            case 72: return "Release Time";
            case 73: return "Attack Time";
            case 74: return "Brightness";
            case 91: return "Reverb";
            case 93: return "Chorus";
            case 98: return "NRPN LSB";
            case 99: return "NRPN MSB";
            case 100: return "RPN LSB";
            case 101: return "RPN MSB";
            case 120: return "All Sound Off";
            case 121: return "Reset All Controllers";
            case 123: return "All Notes Off";
            default: return "CC #" + cc;
        }
    }

    private static String formatKeySignature(int sf, int mi) {
        String[] majorKeys = {"Cb", "Gb", "Db", "Ab", "Eb", "Bb", "F", "C", "G", "D", "A", "E", "B", "F#", "C#"};
        String[] minorKeys = {"Ab", "Eb", "Bb", "F", "C", "G", "D", "A", "E", "B", "F#", "C#", "G#", "D#", "A#"};
        int idx = sf + 7;
        if (idx < 0 || idx >= majorKeys.length) {
            return "sf=" + sf + " mi=" + mi;
        }
        return (mi == 1) ? (minorKeys[idx] + " min") : (majorKeys[idx] + " Maj");
    }

    public static String bytesToHex(byte[] data, int maxBytes) {
        if (data == null || data.length == 0) {
            return "";
        }
        int limit = (maxBytes > 0 && data.length > maxBytes) ? maxBytes : data.length;
        StringBuilder sb = new StringBuilder(limit * 3 + 4);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", data[i] & 0xFF));
        }
        if (limit < data.length) {
            sb.append(" ...");
        }
        return sb.toString();
    }

    public static byte[] parseHexBytes(String hex) {
        if (hex == null) {
            return new byte[0];
        }
        String cleaned = hex.replaceAll("[^0-9A-Fa-f]", "");
        if ((cleaned.length() & 1) != 0) {
            throw new IllegalArgumentException("Stringa esadecimale con numero dispari di cifre.");
        }
        byte[] out = new byte[cleaned.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(cleaned.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    public static int clamp7(int v) {
        return Math.max(0, Math.min(127, v));
    }

    public static long clampTick(long t) {
        return Math.max(0L, t);
    }

    private static long[] readVlq(byte[] data, int pos, int end) {
        long val = 0;
        for (int i = 0; i < 4; i++) {
            if (pos >= end) {
                return null;
            }
            int b = data[pos++] & 0xFF;
            val = (val << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) {
                return new long[]{val, pos};
            }
        }
        return null;
    }

    private static void writeVlq(ByteArrayOutputStream out, long value) {
        long v = Math.max(0L, Math.min(MAX_TICK, value));
        byte[] buf = new byte[4];
        int n = 0;
        buf[n++] = (byte) (v & 0x7F);
        v >>>= 7;
        while (v > 0 && n < 4) {
            buf[n++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        for (int i = n - 1; i >= 0; i--) {
            out.write(buf[i]);
        }
    }

    private static int readUint16BE(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static int readInt32BE(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    private static int readInt32LE(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static void writeUint16BE(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeInt32BE(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeInt32LE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }
}
