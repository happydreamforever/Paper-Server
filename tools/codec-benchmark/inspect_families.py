"""Inspect packet families using this fork's NEB 1.21.11 index source."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re

from benchmark import load

DEFAULT_INDEX = (Path(__file__).resolve().parents[2] / 'network-compression/src/main/java/'
                 'net/solecraft/networkcompression/transport/wire/NebIndex.java')


def read_index(source):
    text = source.read_text()
    paths = list(dict.fromkeys(re.findall(
        r'"([a-z_]+)"', text.split('VANILLA_PATHS = List.of(', 1)[1].split(');', 1)[0])))
    payloads = sorted(re.findall(r'"(neb:[a-z0-9_]+)"', text.split('PAYLOADS =', 1)[1].split('.sorted()', 1)[0]))
    if not paths or not payloads:
        raise ValueError('unsupported NEB index source')
    return paths, payloads


def varint(data, offset):
    value = 0
    for shift in range(0, 35, 7):
        if offset >= len(data):
            raise ValueError('truncated VarInt')
        byte = data[offset]
        offset += 1
        if shift == 28 and byte & 0xF0:
            raise ValueError('VarInt overflow')
        value |= (byte & 127) << shift
        if byte < 128:
            return value, offset
    raise ValueError('invalid VarInt')


def packets(body, index, *, fields=False, direction=None):
    paths, payloads = index
    offset = 0
    while offset < len(body):
        start = offset
        namespace, offset = varint(body, offset)
        if namespace == 0:
            size, offset = varint(body, offset)
            if offset + size > len(body):
                raise ValueError('truncated identifier')
            kind = body[offset:offset + size].decode('utf-8')
            offset += size
        elif namespace == 3 and fields:
            marker, offset = varint(body, offset)
            allowed = {0: 'neb:entity_sync_delta', 1: 'minecraft:keep_alive', 2: 'minecraft:client_tick_end',
                       3: 'minecraft:move_player_compact'}  # any of the four movement packets in compact form
            if marker not in allowed or (direction == 'c2s' and marker == 0) or (direction == 's2c' and marker != 0):
                raise ValueError('invalid field-codec marker/direction')
            kind = allowed[marker]
        else:
            path, offset = varint(body, offset)
            if namespace not in (1, 2) or path >= len(index[namespace - 1]):
                raise ValueError('unknown NEB index')
            kind = 'minecraft:' + paths[path] if namespace == 1 else payloads[path]
        size, offset = varint(body, offset)
        if offset + size > len(body):
            raise ValueError('truncated packet body')
        if namespace == 3 and ((marker == 0 and size < 2) or (marker == 1 and size != 8) or (marker == 2 and size != 0) or (marker == 3 and size < 1)):
            raise ValueError('invalid field-codec frame size')
        offset += size
        yield kind, offset - start


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('files', nargs='+', type=Path)
    parser.add_argument('--index-source', type=Path, default=DEFAULT_INDEX)
    parser.add_argument('--allow-dropped', action='store_true')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    index = read_index(args.index_source)
    report = dict(index_source_sha256=hashlib.sha256(args.index_source.read_bytes()).hexdigest(), files=[])
    for path in args.files:
        rows, dropped = load(path, args.allow_dropped)
        groups = {}
        for view, direction in sorted({row[1:3] for row in rows}):
            if view not in ('aggregate_raw', 'original_packet_with_id'):
                continue
            counts, sizes = Counter(), Counter()
            for row in rows:
                if row[1:3] != (view, direction):
                    continue
                entries = packets(row[4], index, fields=row[3] == 'neb:aggregate_fields_v1', direction=direction) if view == 'aggregate_raw' else [(row[3], len(row[4]))]
                for kind, size in entries:
                    counts[kind] += 1
                    sizes[kind] += size
            groups[f'{view}/{direction}'] = [dict(type=k, bytes=v, packets=counts[k]) for k, v in sizes.most_common()]
        report['files'].append(dict(file=path.name, dropped_records=dropped, families=groups))
    args.output.write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
