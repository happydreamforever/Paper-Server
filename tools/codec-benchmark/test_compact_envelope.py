import unittest

import compact_envelope as compact


def frame(body_size):
    return b'\x7f' + compact.encode_varint(len(compact.LEGACY)) + compact.LEGACY + b'x' * body_size


class CompactEnvelopeTest(unittest.TestCase):
    def test_rewrite_keeps_id_and_payload_and_removes_twenty_four_bytes(self):
        before = frame(10)
        after = compact.rewrite(before)
        self.assertEqual(len(before) - len(after), 24)
        self.assertEqual(after, b'\x7f\x05neb:a' + b'x' * 10)

    def test_crossing_frame_length_boundary_saves_an_extra_byte(self):
        before = frame(96)
        self.assertEqual(len(before), 127)
        self.assertEqual(compact.uncompressed_frame_size(before)
                         - compact.uncompressed_frame_size(compact.rewrite(before)), 25)

    def test_outer_zlib_inputs_are_not_misreported_as_exact(self):
        rows = [(1, 'ordinary_frame_with_id', 'c2s', 'wrapper', frame(200))]
        with self.assertRaisesRegex(ValueError, 'outer zlib'):
            compact.model(rows)
        self.assertEqual(compact.model(rows, -1)['c2s']['identifier_bytes_avoided'], 24)

    def test_aggregate_raw_view_is_not_double_counted(self):
        rows = [(1, 'ordinary_frame_with_id', 'c2s', 'wrapper', frame(10)),
                (1, 'aggregate_raw', 'c2s', 'inner', frame(10))]
        result = compact.model(rows)['c2s']
        self.assertEqual(result['aggregates'], 1)
        self.assertEqual(result['framed_bytes_avoided'], 24)


if __name__ == '__main__':
    unittest.main()
