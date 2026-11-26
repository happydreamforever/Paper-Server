import io
import struct
import tempfile
import unittest
from pathlib import Path

import benchmark as bench
import inspect_families as families


def utf(value):
    encoded = value.encode('utf-8')
    return struct.pack('>H', len(encoded)) + encoded


def fixture(path, *, dropped=0, ns=1, direction='s2c'):
    record = (struct.pack('>q', ns) + utf('aggregate_raw') + utf(direction)
              + utf('neb:aggregate') + struct.pack('>I', 3) + b'abc')
    data = b'SCPR\0\0\0\1' + struct.pack('>I', len(record)) + record
    path.write_bytes(data)
    Path(str(path) + '.txt').write_text(
        f'format=1\naccepted_bytes={len(data) - 8}\ndropped_records={dropped}\n')


class ReaderTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / 'test.scpr'

    def test_roundtrip(self):
        fixture(self.path)
        rows, dropped = bench.load(self.path)
        self.assertEqual(rows, [(1, 'aggregate_raw', 's2c', 'neb:aggregate', b'abc')])
        self.assertEqual(dropped, 0)

    def test_dropped_recordings_require_explicit_subset_mode(self):
        fixture(self.path, dropped=7)
        with self.assertRaisesRegex(ValueError, 'dropped 7'):
            bench.load(self.path)
        self.assertEqual(bench.load(self.path, True)[1], 7)

    def test_completion_report_required(self):
        fixture(self.path)
        Path(str(self.path) + '.txt').unlink()
        with self.assertRaisesRegex(ValueError, 'completion report'):
            bench.load(self.path)

    def test_truncation_and_length_limit(self):
        fixture(self.path)
        self.path.write_bytes(self.path.read_bytes()[:-1])
        with self.assertRaisesRegex(ValueError, 'truncated'):
            bench.load(self.path)
        self.path.write_bytes(b'SCPR\0\0\0\1' + struct.pack('>I', 0xFFFFFFFF))
        with self.assertRaisesRegex(ValueError, 'record length'):
            bench.load(self.path)

    def test_completion_byte_count_must_match(self):
        fixture(self.path)
        footer = Path(str(self.path) + '.txt')
        footer.write_text('format=1\naccepted_bytes=0\ndropped_records=0\n')
        with self.assertRaisesRegex(ValueError, 'byte count mismatch'):
            bench.load(self.path)

    def test_invalid_timestamp_or_direction(self):
        for settings in ({'ns': -1}, {'direction': 'invalid'}):
            fixture(self.path, **settings)
            with self.assertRaisesRegex(ValueError, 'timestamp/direction'):
                bench.load(self.path)

    def test_modified_utf8_null_and_surrogate_pair(self):
        body = b'a\xc0\x80\xed\xa0\xbd\xed\xb8\x80'
        self.assertEqual(bench.mutf(io.BytesIO(struct.pack('>H', len(body)) + body)), 'a\0\U0001f600')


class ReplayTest(unittest.TestCase):
    def test_batch_replay_including_large_brotli_output_and_bypass(self):
        bodies = [b'a', b'abcd' * 20000, bytes(range(256)) * 200,
                  b'last' * 1000, b'']
        for codec in ('zstd-3', 'zstd-9', 'brotli-4', 'brotli-9', 'lzma-6-independent'):
            with self.subTest(codec=codec):
                result = bench.replay(bodies, codec)
                self.assertGreater(result['aggregate_payload_bytes'], 0)

    def test_small_packets_do_not_advance_codec_history(self):
        for codec in ('zstd-3', 'brotli-4'):
            base = bench.replay([b'hello' * 100], codec)['aggregate_payload_bytes']
            mixed = bench.replay([b'x', b'hello' * 100], codec)['aggregate_payload_bytes']
            self.assertEqual(mixed, base + 2)


class FamilyTest(unittest.TestCase):
    def test_indexed_and_literal_types_preserve_frame_size(self):
        index = (['move_player_pos'], ['neb:chunk_hash'])
        body = b'\x01\x00\x02ab\x02\x00\x01c\x00\x04x:hi\x00'
        self.assertEqual(list(families.packets(body, index)), [
            ('minecraft:move_player_pos', 5), ('neb:chunk_hash', 4), ('x:hi', 7)])

    def test_rejects_truncated_unknown_and_overflowing_frames(self):
        for body in (b'\x03\x00\x00', b'\x01\x05\x00', b'\x01\x00\x05a',
                     b'\x80', b'\xff\xff\xff\xff\xff'):
            with self.subTest(body=body), self.assertRaises(ValueError):
                list(families.packets(body, (['move_player_pos'], [])))

    def test_field_markers_require_explicit_recording_kind_and_direction(self):
        index = (['entity_position_sync'], [])
        entity = bytes([3, 0, 2, 1, 0])
        keepalive = bytes([3, 1, 8]) + bytes(8)
        tick = bytes([3, 2, 0])
        self.assertEqual(list(families.packets(entity, index, fields=True, direction='s2c')),
                         [('neb:entity_sync_delta', 5)])
        self.assertEqual(list(families.packets(keepalive + tick, index, fields=True, direction='c2s')),
                         [('minecraft:keep_alive', 11), ('minecraft:client_tick_end', 3)])
        movement = bytes([3, 3, 4, 1, 2, 4, 6])
        self.assertEqual(list(families.packets(movement, index, fields=True, direction='c2s')),
                         [('minecraft:move_player_compact', 7)])
        for body, fields, direction in ((entity, False, 's2c'), (entity, True, 'c2s'),
                                        (keepalive, True, 's2c'), (b'\x03\x03\x00', True, 'c2s'),
                                        (b'\x03\x01\x00', True, 'c2s'), (b'\x03\x02\x01x', True, 'c2s')):
            with self.subTest(body=body, fields=fields, direction=direction), self.assertRaises(ValueError):
                list(families.packets(body, index, fields=fields, direction=direction))

    def test_fork_index_contains_expected_packet_families(self):
        paths, payloads = families.read_index(families.DEFAULT_INDEX)
        self.assertIn('move_player_pos', paths)
        self.assertIn('level_chunk_with_light', paths)
        self.assertIn('neb:chunk_hash', payloads)


if __name__ == '__main__':
    unittest.main()
