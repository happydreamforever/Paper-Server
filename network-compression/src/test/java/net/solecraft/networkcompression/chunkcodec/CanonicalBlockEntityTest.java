package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class CanonicalBlockEntityTest {
    private interface Body { void write(DataOutputStream out) throws IOException; }

    private static byte[] bytes(Body body) throws IOException {
        var bytes = new ByteArrayOutputStream();
        body.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static void entity(DataOutputStream out, int xz, int y, boolean swapped) throws IOException {
        out.writeByte(xz);
        out.writeShort(y);
        out.writeByte(9); // type
        out.writeByte(10);
        Body number = o -> { o.writeByte(2); o.writeUTF("Delay"); o.writeShort(20); };
        Body list = o -> {
            o.writeByte(9); o.writeUTF("Items"); o.writeByte(10); o.writeInt(1);
            if (swapped) { o.writeByte(8); o.writeUTF("b"); o.writeUTF("two"); o.writeByte(1); o.writeUTF("a"); o.writeByte(1); }
            else { o.writeByte(1); o.writeUTF("a"); o.writeByte(1); o.writeByte(8); o.writeUTF("b"); o.writeUTF("two"); }
            o.writeByte(0);
        };
        if (swapped) { list.write(out); number.write(out); } else { number.write(out); list.write(out); }
        out.writeByte(0);
    }

    private static byte[] canonical(byte[] list) {
        var out = new ChunkBodyCodec.Out();
        LightModel.canonicalBlockEntities(list, 0, list.length, out);
        return out.toArray();
    }

    @Test void entityAndKeyOrderDoNotMatter() throws IOException {
        byte[] one = bytes(o -> { o.writeByte(2); entity(o, 0x12, -40, false); entity(o, 0x34, 10, false); });
        byte[] other = bytes(o -> { o.writeByte(2); entity(o, 0x34, 10, true); entity(o, 0x12, -40, true); });
        assertArrayEquals(canonical(one), canonical(other));
        assertArrayEquals(canonical(one), canonical(canonical(other)));
    }

    @Test void lootTablesAreLeftOutAsSomeServersDo() throws IOException {
        Body pot = o -> { o.writeByte(8); o.writeUTF("sherds"); o.writeUTF("brick"); };
        byte[] with = bytes(o -> {
            o.writeByte(1); o.writeByte(1); o.writeShort(5); o.writeByte(9); o.writeByte(10);
            o.writeByte(8); o.writeUTF("LootTable"); o.writeUTF("minecraft:pots/trial_chambers/corridor");
            o.writeByte(4); o.writeUTF("LootTableSeed"); o.writeLong(42);
            pot.write(o); o.writeByte(0);
        });
        byte[] without = bytes(o -> {
            o.writeByte(1); o.writeByte(1); o.writeShort(5); o.writeByte(9); o.writeByte(10);
            pot.write(o); o.writeByte(0);
        });
        assertArrayEquals(canonical(without), canonical(with));
    }

    @Test void noDataAndAnEmptyCompoundBecomeTheSame() throws IOException {
        byte[] none = bytes(o -> { o.writeByte(1); o.writeByte(1); o.writeShort(5); o.writeByte(9); o.writeByte(0); });
        byte[] empty = bytes(o -> { o.writeByte(1); o.writeByte(1); o.writeShort(5); o.writeByte(9); o.writeByte(10); o.writeByte(0); });
        byte[] onlyLoot = bytes(o -> {
            o.writeByte(1); o.writeByte(1); o.writeShort(5); o.writeByte(9); o.writeByte(10);
            o.writeByte(4); o.writeUTF("LootTableSeed"); o.writeLong(42); o.writeByte(0);
        });
        assertArrayEquals(none, canonical(none));
        assertArrayEquals(none, canonical(empty));
        assertArrayEquals(none, canonical(onlyLoot));
    }

    @Test void anEmptyListStaysAndATruncatedOneIsRejected() throws IOException {
        assertArrayEquals(new byte[] {0}, canonical(new byte[] {0}));
        byte[] whole = bytes(o -> { o.writeByte(1); entity(o, 1, 1, false); });
        assertThrows(IllegalArgumentException.class, () -> canonical(java.util.Arrays.copyOf(whole, whole.length - 3)));
    }
}
