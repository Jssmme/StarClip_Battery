package com.yg.starclipbattery;

public final class ProtocolSelfTest {
    public static void main(String[] args) {
        assertEquals("4D 4A 30 30 31 01 01 04 00 04 00 00 00 83 7C", Protocol.hex(Protocol.QUERY_FIT));
        assertEquals("4D 4A 30 30 31 01 01 05 00 04 00 01 00 00 7C A1", Protocol.hex(Protocol.QUERY_MUSIC));
        assertEquals("4D 4A 30 30 31 01 01 04 00 04 00 00 00 83 7C",
                Protocol.hex(Protocol.appendCrc(Protocol.hex("4D4A3030310101040004000000"))));
        assertEquals("4D 4A 30 30 31 01 01 05 00 04 00 01 00 00 7C A1",
                Protocol.hex(Protocol.appendCrc(Protocol.hex("4D4A303031010105000400010000"))));
        assertEquals("4D 4A 30 30 31 01 01 04 00 09 00 00 00 81 D0",
                Protocol.hex(Protocol.appendCrc(Protocol.hex("4D4A3030310101040009000000"))));
        assertEquals("31 32 33 34 35 36 37 38 39 3D BB", Protocol.hex(Protocol.appendCrc("123456789".getBytes())));

        // Synthetic bytes test only the three battery offsets, not a captured frame.
        byte[] synthetic = Protocol.hex("4D4A30303102010400040000005A5A46" + "000000000000000000");
        Protocol.Reading reading = Protocol.parseBattery(synthetic);
        if (reading == null) {
            throw new AssertionError("Synthetic frame did not parse");
        }
        assertEquals("90%", reading.leftText());
        assertEquals("90%", reading.rightText());
        assertEquals("70%", reading.caseText());
        assertEquals(90, reading.leftPercent());
        Protocol.Reading unknown = Protocol.parseBattery(Protocol.hex("4D4A3030310201040004000000FF0050"));
        if (unknown == null) {
            throw new AssertionError("Unknown-value frame did not parse");
        }
        assertEquals("--", unknown.leftText());
        assertEquals("--", unknown.rightText());
        assertEquals("80%", unknown.caseText());
        assertEquals(null, Protocol.parseBattery(Protocol.hex("020106")));
        System.out.println("ProtocolSelfTest: OK");
    }

    private static void assertEquals(Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("expected=" + expected + " actual=" + actual);
        }
    }
}
