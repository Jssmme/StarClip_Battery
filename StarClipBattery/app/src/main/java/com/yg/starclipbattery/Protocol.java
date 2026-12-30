package com.yg.starclipbattery;

import java.util.Arrays;
import java.util.UUID;

/** StarClip local GATT protocol recovered from the two official APKs. */
public final class Protocol {
    public static final UUID SERVICE = UUID.fromString("0000ac00-0000-1000-8000-00805f9b34fb");
    public static final UUID WRITE = UUID.fromString("0000ac01-0000-1000-8000-00805f9b34fb");
    public static final UUID NOTIFY = UUID.fromString("0000ac02-0000-1000-8000-00805f9b34fb");
    public static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public static final int VARIANT_FIT = 0;
    public static final int VARIANT_MUSIC = 1;

    /** Exact frame sent by Fit 2.2.100, including its CRC. */
    public static final byte[] QUERY_FIT = hex("4D4A3030310101040004000000837C");

    /** Frame reconstructed from Music 2.3.204's MJCommandValue code path. */
    public static final byte[] QUERY_MUSIC = hex("4D4A3030310101050004000100007CA1");

    private static final byte[] RESPONSE_PREFIX = hex("4D4A30303102");

    private Protocol() {
    }

    public static byte[] frameForVariant(int variant) {
        return variant == VARIANT_MUSIC ? QUERY_MUSIC : QUERY_FIT;
    }

    public static String variantName(int variant) {
        return variant == VARIANT_MUSIC ? "B / Music 2.3.204" : "A / Fit 2.2.100";
    }

    public static String variantKey(int variant) {
        return variant == VARIANT_MUSIC ? "B" : "A";
    }

    public static int variantFromKey(String key) {
        return "B".equals(key) ? VARIANT_MUSIC : VARIANT_FIT;
    }

    /** Reflected CRC-16 with polynomial 0xA001, init 0, low byte first. */
    public static int crc16(byte[] data) {
        int crc = 0;
        for (byte item : data) {
            crc ^= item & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) != 0 ? (crc >> 1) ^ 0xA001 : crc >> 1;
            }
        }
        return crc & 0xFFFF;
    }

    public static byte[] appendCrc(byte[] body) {
        int crc = crc16(body);
        byte[] result = Arrays.copyOf(body, body.length + 2);
        result[result.length - 2] = (byte) (crc & 0xFF);
        result[result.length - 1] = (byte) ((crc >> 8) & 0xFF);
        return result;
    }

    public static String hex(byte[] value) {
        if (value == null) {
            return "";
        }
        StringBuilder output = new StringBuilder(value.length * 3);
        for (int index = 0; index < value.length; index++) {
            if (index > 0) {
                output.append(' ');
            }
            int octet = value[index] & 0xFF;
            if (octet < 16) {
                output.append('0');
            }
            output.append(Integer.toHexString(octet).toUpperCase());
        }
        return output.toString();
    }

    public static byte[] hex(String text) {
        String clean = text.replace(" ", "").replace(":", "");
        if ((clean.length() & 1) != 0) {
            throw new IllegalArgumentException("Odd hex length");
        }
        byte[] output = new byte[clean.length() / 2];
        for (int index = 0; index < output.length; index++) {
            output[index] = (byte) Integer.parseInt(clean.substring(index * 2, index * 2 + 2), 16);
        }
        return output;
    }

    /**
     * Parse a full AC02 notification.
     *
     * Confirmed: prefix bytes 0..5, response type 04 at byte 9, and battery
     * bytes 13/14/15. Response tail checksum and fragmentation are deliberately
     * not assumed until a hardware capture confirms them.
     */
    public static Reading parseBattery(byte[] value) {
        if (value == null) {
            return null;
        }
        int offset = indexOf(value, RESPONSE_PREFIX);
        if (offset < 0 || value.length - offset < 16) {
            return null;
        }
        if ((value[offset + 9] & 0xFF) != 0x04) {
            return null;
        }
        return new Reading(
                value[offset + 13] & 0xFF,
                value[offset + 14] & 0xFF,
                value[offset + 15] & 0xFF,
                Arrays.copyOfRange(value, offset, value.length));
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int index = 0; index <= haystack.length - needle.length; index++) {
            for (int sub = 0; sub < needle.length; sub++) {
                if (haystack[index + sub] != needle[sub]) {
                    continue outer;
                }
            }
            return index;
        }
        return -1;
    }

    public static final class Reading {
        public final int left;
        public final int right;
        public final int chargingCase;
        public final byte[] rawFrame;

        public Reading(int left, int right, int chargingCase, byte[] rawFrame) {
            this.left = left;
            this.right = right;
            this.chargingCase = chargingCase;
            this.rawFrame = rawFrame;
        }

        public String leftText() {
            return display(left);
        }

        public String rightText() {
            return display(right);
        }

        public String caseText() {
            return display(chargingCase);
        }

        public int leftPercent() {
            return percent(left);
        }

        public int rightPercent() {
            return percent(right);
        }

        public int casePercent() {
            return percent(chargingCase);
        }

        private static String display(int raw) {
            return raw >= 1 && raw <= 100 ? raw + "%" : "--";
        }

        private static int percent(int raw) {
            return raw >= 1 && raw <= 100 ? raw : 0;
        }
    }
}
