package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4Java;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Fast-handle behavior when valid block syntax produces fewer than originalLen bytes. */
class FastDecompressorTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();

    @Test
    void completeAndCorrectlySizedMutatedBlocksDecodeWithEveryFastHandle() {
        byte[] complete = completeBlock();
        byte[] mutated = underfilledMutation();
        for (NamedDecompressor named : handles()) {
            byte[] completeOutput = new byte[17];
            named.decompressor().decompress(complete, 0, completeOutput, 0, 17);
            assertArrayEquals(expected(17), completeOutput, named.name() + " complete control");

            byte[] mutatedOutput = new byte[13];
            named.decompressor().decompress(mutated, 0, mutatedOutput, 0, 13);
            assertArrayEquals(expected(13), mutatedOutput, named.name() + " correctly sized control");
        }
    }

    @Test
    void fastHandlesRejectPrematureSourceEndInsteadOfLeavingAStaleSuffix() {
        byte[] mutated = underfilledMutation();
        byte[] referenceOutput = new byte[17];
        assertThrows(net.jpountz.lz4.LZ4Exception.class,
                () -> REFERENCE.fastDecompressor().decompress(mutated, 0, referenceOutput, 0, 17),
                "reference fast decompressor must reject the underfilled destination control");

        List<Executable> checks = new ArrayList<>();
        for (NamedDecompressor named : handles()) {
            checks.add(() -> {
                byte[] output = new byte[17];
                Arrays.fill(output, (byte) 0x5A);
                assertThrows(LZ4Exception.class,
                        () -> named.decompressor().decompress(mutated, 0, output, 0, 17),
                        named.name() + " accepted only 13 restored bytes as an originalLen=17 result");
            });
        }
        assertAll(checks);
    }

    private static byte[] completeBlock() {
        byte[] block = new byte[13];
        block[0] = 0x14; // one literal followed by an eight-byte match
        block[1] = 'A';
        block[2] = 1;
        block[3] = 0;
        block[4] = (byte) 0x80; // mandatory final eight-literal sequence
        Arrays.fill(block, 5, block.length, (byte) 'B');
        return block;
    }

    private static byte[] underfilledMutation() {
        byte[] block = completeBlock();
        block[0] = 0x10; // match-length nibble 4 -> 0: 17 decoded bytes become 13
        return block;
    }

    private static byte[] expected(int length) {
        byte[] expected = new byte[length];
        Arrays.fill(expected, 0, length - 8, (byte) 'A');
        Arrays.fill(expected, length - 8, length, (byte) 'B');
        return expected;
    }

    private record NamedDecompressor(String name, LZ4.Decompressor decompressor) {}

    private static List<NamedDecompressor> handles() {
        return List.of(
                new NamedDecompressor("LZ4.decompress", LZ4.decompress()),
                new NamedDecompressor("LZ4.decompressor", LZ4.decompressor()),
                new NamedDecompressor("LZ4.decompressJava", LZ4.decompressJava()),
                new NamedDecompressor("LZ4Java.fastDecompressor", LZ4Java.fastDecompressor()),
                new NamedDecompressor("new LZ4Java(1)", new LZ4Java(1)));
    }
}
