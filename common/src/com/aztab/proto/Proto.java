package com.aztab.proto;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;

/**
 * Wire protocol shared by phone (host) and tablet (display).
 * Every message: int length (bytes after this int), byte type, payload.
 */
public final class Proto {
    private Proto() {}

    public static final UUID SERVICE_UUID = UUID.fromString("6b1c3a52-8d2e-4c1f-9a7e-a27ab5c0ee01");
    public static final String SERVICE_NAME = "AzTabLink";
    public static final int VERSION = 1;

    // ---- tablet -> phone ----
    public static final byte HELLO = 1;       // int proto, int appVersion, int quality
    public static final byte TOUCH = 2;       // byte action, byte pointer, float x, float y, int tMs
    public static final byte MEDIA_CMD = 3;   // byte cmd, long arg
    public static final byte NAV = 4;         // byte nav
    public static final byte LAUNCH = 5;      // UTF package
    public static final byte QUALITY = 6;     // int quality
    public static final byte REQ_KEYFRAME = 7;
    public static final byte START_SHARE = 8; // ask phone to show the screen-share prompt
    public static final byte PONG = 9;        // long phoneTimeMs (echo of PING)
    public static final byte LIB_BROWSE = 12;  // UTF parentId ("" = library root)
    public static final byte LIB_PLAY = 13;    // UTF mediaId
    public static final byte MUSIC_SEARCH = 14; // UTF query
    public static final byte MEDIA_ACTION = 15; // UTF custom action id (thumbs up/down, ...)
    public static final byte TYPE_TEXT = 16;   // UTF text typed on the tablet keyboard
    public static final byte TYPE_KEY = 17;    // int Android keycode (Enter, Del)
    public static final byte VIEWPORT = 11;   // int w, int h, int dpi (tablet video area)
    public static final byte STATS = 10;      // int framesRendered, int avgDelayMs, int maxDelayMs, int rxBytes, int intervalMs

    // ---- phone -> tablet ----
    public static final byte VIDEO_CONFIG = 20; // int w, int h
    public static final byte VIDEO_FRAME = 21;  // byte flags, bytes...
    public static final byte MEDIA_META = 22;   // UTF title, artist, album, app; long durationMs
    public static final byte MEDIA_STATE = 23;  // byte playing, long positionMs, float speed
    public static final byte MEDIA_ART = 24;    // jpeg bytes (empty = none)
    public static final byte STATUS = 25;       // byte sharing(0/1), UTF message, byte virtual(0/1)
    public static final byte APK_BEGIN = 26;    // int versionCode, int size
    public static final byte APK_DATA = 27;     // bytes
    public static final byte APK_END = 28;
    public static final byte APPS = 29;         // int n, then n x (UTF pkg, UTF label, int len, png)
    public static final byte PING = 30;         // long phoneTimeMs
    public static final byte LIB_ITEMS = 31;    // UTF parentId, UTF title, int n, n x (UTF id, UTF title, UTF subtitle, byte flags, blob jpeg)
    public static final byte LIB_ERROR = 32;    // UTF message
    public static final byte MEDIA_ACTIONS = 33; // int n, n x (UTF id, UTF name)
    public static final byte WIFI_JOIN = 35;    // UTF ssid, UTF passphrase — the phone's private AzTab hotspot
    public static final byte NET_ADDRS = 34;    // int n, n x UTF ipv4 — phone's local addresses for a Wi-Fi upgrade
    public static final int ITEM_BROWSABLE = 1, ITEM_PLAYABLE = 2;

    public static final byte TOUCH_DOWN = 0, TOUCH_MOVE = 1, TOUCH_UP = 2, TOUCH_CANCEL = 3;
    public static final byte CMD_PLAYPAUSE = 0, CMD_NEXT = 1, CMD_PREV = 2, CMD_SEEK = 3;
    public static final byte NAV_BACK = 0, NAV_HOME = 1, NAV_RECENTS = 2, NAV_NOTIFICATIONS = 3;
    public static final int FLAG_CONFIG = 1, FLAG_KEY = 2;

    /** Quality presets: long side of the video in px, bitrate bps, max fps. */
    public static final int[][] QUALITY_PRESETS = {
            {800, 600_000, 15},
            {1024, 1_000_000, 20},
            {1280, 1_600_000, 24},
            {1600, 2_500_000, 30},
    };
    public static final String[] QUALITY_NAMES = {"Low", "Medium", "High", "Max"};

    /** Builder for one framed message. */
    public static final class Msg {
        private final ByteArrayOutputStream bos;
        public final DataOutputStream out;

        public Msg(byte type) { this(type, 64); }

        public Msg(byte type, int sizeHint) {
            bos = new ByteArrayOutputStream(sizeHint + 5);
            out = new DataOutputStream(bos);
            try {
                out.writeInt(0);
                out.writeByte(type);
            } catch (IOException ignored) {}
        }

        public Msg b(int v) { try { out.writeByte(v); } catch (IOException ignored) {} return this; }
        public Msg i(int v) { try { out.writeInt(v); } catch (IOException ignored) {} return this; }
        public Msg l(long v) { try { out.writeLong(v); } catch (IOException ignored) {} return this; }
        public Msg f(float v) { try { out.writeFloat(v); } catch (IOException ignored) {} return this; }
        public Msg s(String v) { try { out.writeUTF(v == null ? "" : v); } catch (IOException ignored) {} return this; }
        public Msg bytes(byte[] v, int off, int len) { try { out.write(v, off, len); } catch (IOException ignored) {} return this; }
        public Msg blob(byte[] v) {
            if (v == null) v = new byte[0];
            i(v.length);
            return bytes(v, 0, v.length);
        }

        public byte[] build() {
            byte[] a = bos.toByteArray();
            int n = a.length - 4;
            a[0] = (byte) (n >>> 24); a[1] = (byte) (n >>> 16); a[2] = (byte) (n >>> 8); a[3] = (byte) n;
            return a;
        }
    }

    /** Reads one message; returns array whose [0] is the type and the rest is payload. */
    public static byte[] read(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n <= 0 || n > 16 * 1024 * 1024) throw new IOException("bad frame length " + n);
        byte[] a = new byte[n];
        in.readFully(a);
        return a;
    }

    public static byte[] readBlob(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 16 * 1024 * 1024) throw new IOException("bad blob " + n);
        byte[] a = new byte[n];
        in.readFully(a);
        return a;
    }
}
