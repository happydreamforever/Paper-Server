package net.solecraft.networkcompression.transport;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Random;
import net.solecraft.networkcompression.transport.wire.EntitySyncDeltaCodec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EntitySyncDeltaCodecTest {
    @Test void repeatOnlyFallbackSeedsTheNextExactRepeat() {
        var encoder = new EntitySyncDeltaCodec();
        var decoder = new EntitySyncDeltaCodec();
        byte[] original = body(300, new byte[57]);
        assertNull(encoder.encodeRepeat(original)); decoder.remember(original);
        byte[] changed = original.clone(); changed[2 + 17] = 91;
        assertNull(encoder.encodeRepeat(changed)); decoder.remember(changed);
        byte[] repeat = encoder.encodeRepeat(changed);
        assertArrayEquals(new byte[]{(byte) 0xac, 2, 0}, repeat);
        assertArrayEquals(changed, decoder.decode(repeat));
        assertNull(encoder.encodeRepeat(original)); decoder.remember(original);
        assertArrayEquals(original, decoder.decode(encoder.encodeRepeat(original)));
    }

    @Test void deterministicFixtureAndExactRepeats() {
        var encoder = new EntitySyncDeltaCodec();
        var decoder = new EntitySyncDeltaCodec();
        byte[] original = body(300, new byte[57]);
        assertNull(encoder.encode(original));
        decoder.remember(original);
        assertArrayEquals(new byte[]{(byte) 0xac, 2, 0}, encoder.encode(original));
        assertArrayEquals(original, decoder.decode(new byte[]{(byte) 0xac, 2, 0}));
        byte[] changed = original.clone();
        changed[2] = 17; changed[4] = 34;
        byte[] delta = encoder.encode(changed);
        assertArrayEquals(new byte[]{(byte) 0xac, 2, 5, 17, 34}, delta);
        assertArrayEquals(changed, decoder.decode(delta));
    }

    @Test void allFieldBitsAndArbitraryIeeeValuesRoundTrip() {
        var encoder = new EntitySyncDeltaCodec();
        var decoder = new EntitySyncDeltaCodec();
        byte[] original = body(Integer.MAX_VALUE, new byte[57]);
        assertNull(encoder.encode(original)); decoder.remember(original);
        // Includes sign bits, noncanonical NaNs and negative zero: these are just bytes.
        for (int bit = 0; bit < 57; bit++) {
            byte[] changed = original.clone(); changed[5 + bit] = (byte) (bit % 2 == 0 ? 0x80 : 0xff);
            byte[] delta = encoder.encode(changed);
            assertNotNull(delta); assertArrayEquals(changed, decoder.decode(delta));
            original = changed;
        }
    }

    @Test void incompressibleFullBodiesStillAdvanceHistory() {
        var encoder = new EntitySyncDeltaCodec();
        var decoder = new EntitySyncDeltaCodec();
        byte[] original = body(1, new byte[57]);
        encoder.encode(original); decoder.remember(original);
        byte[] changed = original.clone(); Arrays.fill(changed, 1, changed.length, (byte) 7);
        assertNull(encoder.encode(changed)); decoder.remember(changed);
        assertArrayEquals(changed, decoder.decode(encoder.encode(changed)));
    }

    @Test void randomInterleavedEntitiesPreserveEveryBody() {
        var encoder = new EntitySyncDeltaCodec();
        var decoder = new EntitySyncDeltaCodec();
        Random random = new Random(20261114);
        byte[][] fields = new byte[37][57];
        for (int n = 0; n < 10000; n++) {
            int id = random.nextInt(fields.length);
            if (n % 13 == 0) random.nextBytes(fields[id]);
            else for (int k = 0; k < random.nextInt(6); k++) fields[id][random.nextInt(57)] = (byte) random.nextInt();
            byte[] original = body(id, fields[id]);
            byte[] delta = encoder.encode(original);
            if (delta == null) decoder.remember(original);
            else { assertTrue(delta.length < original.length); assertArrayEquals(original, decoder.decode(delta)); }
        }
    }

    @Test void deterministicBoundedEvictionAndIdReuse() {
        var encoder = new EntitySyncDeltaCodec();
        var decoder = new EntitySyncDeltaCodec();
        for (int id = 0; id < EntitySyncDeltaCodec.MAX_ENTITIES; id++) {
            byte[] original = body(id, new byte[57]);
            assertNull(encoder.encode(original)); decoder.remember(original);
        }
        // Updating the oldest ID must not move it to the end of the eviction queue.
        assertArrayEquals(body(0, new byte[57]), decoder.decode(encoder.encode(body(0, new byte[57]))));
        byte[] next = body(EntitySyncDeltaCodec.MAX_ENTITIES, new byte[57]);
        assertNull(encoder.encode(next)); decoder.remember(next);
        assertThrows(IllegalArgumentException.class, () -> decoder.decode(new byte[]{0, 0}));
        byte[] reuse = body(0, new byte[57]); reuse[1] = 42;
        assertNull(encoder.encode(reuse)); decoder.remember(reuse);
        assertArrayEquals(reuse, decoder.decode(encoder.encode(reuse)));
    }

    @Test void ownershipDoesNotLeakAndConnectionsAreIndependent() {
        var encoder = new EntitySyncDeltaCodec();
        var decoder = new EntitySyncDeltaCodec();
        byte[] original = body(1, new byte[57]);
        encoder.encode(original); decoder.remember(original);
        original[1] = 99;
        byte[] expected = body(1, new byte[57]);
        byte[] delta = encoder.encode(expected);
        assertArrayEquals(new byte[]{1, 0}, delta);
        byte[] reconstructed = decoder.decode(delta); reconstructed[1] = 66;
        assertArrayEquals(expected, decoder.decode(new byte[]{1, 0}));
        assertThrows(IllegalArgumentException.class, () -> new EntitySyncDeltaCodec().decode(delta));
        encoder.clear(); decoder.clear();
        assertNull(encoder.encode(expected));
        assertThrows(IllegalArgumentException.class, () -> decoder.decode(delta));
    }

    @Test void malformedDeltasDoNotAdvanceHistory() {
        var decoder = new EntitySyncDeltaCodec();
        byte[] original = body(1, new byte[57]); decoder.remember(original);
        byte[][] malformed = {
            {}, {1}, {(byte) 0x81, 0, 0}, {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x0f, 0},
            {1, (byte) 0x80, 0}, {1, 1}, {1, 0, 1}, {2, 0},
            {1, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, (byte) 0x80, (byte) 0x80, 2},
            {1, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x81}
        };
        for (byte[] bytes : malformed) {
            assertThrows(IllegalArgumentException.class, () -> decoder.decode(bytes), Arrays.toString(bytes));
            assertArrayEquals(original, decoder.decode(new byte[]{1, 0}));
        }
        assertThrows(IllegalArgumentException.class, () -> decoder.decode(null));
    }

    @Test void unsupportedOrdinaryBodiesAreIgnored() {
        var codec = new EntitySyncDeltaCodec();
        assertNull(codec.encode(null)); codec.remember(null);
        for (int size : new int[]{0, 1, 57, 63, 100}) {
            byte[] unsupported = new byte[size];
            assertNull(codec.encode(unsupported)); codec.remember(unsupported);
        }
        byte[] noncanonical = new byte[59]; noncanonical[0] = (byte) 0x80;
        assertNull(codec.encode(noncanonical)); codec.remember(noncanonical);
        assertThrows(IllegalArgumentException.class, () -> codec.decode(new byte[]{0, 0}));
    }

    private static byte[] body(int id, byte[] fields) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        do {
            int value = id & 127; id >>>= 7;
            out.write(id == 0 ? value : value | 128);
        } while (id != 0);
        out.writeBytes(fields);
        return out.toByteArray();
    }
}
