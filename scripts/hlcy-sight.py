"""Halcyon - writes paper-server/src/main/resources/hlcy/sight.txt: which parts of every block nobody can look through (see HlcyOpaque).
Needed again after an update of Minecraft: python scripts/hlcy-sight.py <minecraft client jar> <states file> <output>
The states file has a line "block|property=value,property=value" for every state, in the order of getStateDefinition().getPossibleStates().
Output: lines "box box ...", a shape each, box = x1,y1,z1,x2,y2,z2 in sixteenths; an empty line; lines "block shape*count shape ...", a shape for every state.
"""
import json, math, struct, sys, zipfile, zlib
from functools import lru_cache

ASSETS = 'assets/minecraft/'
FULL = ((0, 0, 0, 16, 16, 16),)
RENAMED = {}
jar = zipfile.ZipFile(sys.argv[1])
files = set(jar.namelist())


def name(text):
    return text.split(':')[-1]


def alpha(png):
    at, data, transparent = 8, b'', None
    while at < len(png):
        size, = struct.unpack('>I', png[at:at + 4])
        kind, chunk = png[at + 4:at + 8], png[at + 8:at + 8 + size]
        at += 12 + size
        if kind == b'IHDR': width, height, depth, color, _, _, interlaced = struct.unpack('>IIBBBBB', chunk)
        elif kind == b'IDAT': data += chunk
        elif kind == b'tRNS': transparent = chunk
    assert not interlaced and depth <= 8
    channels = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}[color]
    raw, step, line = zlib.decompress(data), max(1, channels * depth // 8), (width * channels * depth + 7) // 8
    rows, before = [], bytearray(line)
    for y in range(height):
        kind, row = raw[y * (line + 1)], bytearray(raw[y * (line + 1) + 1:(y + 1) * (line + 1)])
        for i in range(line):
            a, b, c = row[i - step] if i >= step else 0, before[i], before[i - step] if i >= step else 0
            p = a + b - c
            paeth = a if abs(p - a) <= abs(p - b) and abs(p - a) <= abs(p - c) else b if abs(p - b) <= abs(p - c) else c
            row[i] = row[i] + (0, a, b, (a + b) // 2, paeth)[kind] & 255
        before = row
        values = []
        for x in range(width):
            if depth == 8: pixel = tuple(row[x * channels:(x + 1) * channels])
            else: pixel = (row[x * depth // 8] >> (8 - depth - x * depth % 8) & (1 << depth) - 1,)
            if color in (4, 6): values.append(pixel[-1])
            elif transparent is None: values.append(255)
            elif color == 3: values.append(transparent[pixel[0]] if pixel[0] < len(transparent) else 255)
            else: values.append(0 if pixel == struct.unpack('>%dH' % channels, transparent) else 255)
        rows.append(values)
    return rows


@lru_cache(None)
def texture(path):
    return alpha(jar.read(ASSETS + 'textures/' + name(path) + '.png'))


@lru_cache(None)
def model(path):
    data = json.loads(jar.read(ASSETS + 'models/' + name(path) + '.json'))
    textures, elements = model(data['parent']) if 'parent' in data and 'builtin' not in data['parent'] else ({}, None)
    return {**textures, **data.get('textures', {})}, data.get('elements', elements)


def find(textures, reference):
    while reference is not None and not isinstance(reference, dict) and reference.startswith('#'): reference = textures.get(reference[1:])
    return reference['sprite'] if isinstance(reference, dict) else reference


# side: axis of the face, axes that u and v of the texture follow, whether they run backwards
SIDES = {'west': (0, 2, 1, False, True), 'east': (0, 2, 1, True, True), 'down': (1, 0, 2, False, True),
         'up': (1, 0, 2, False, False), 'north': (2, 0, 1, True, True), 'south': (2, 0, 1, False, True)}


def face_boxes(low, high, side, face, textures):
    """the opaque part of a face as flat boxes, and whether that is all of it"""
    axis, along_u, along_v, back_u, back_v = SIDES[side]
    pixels = texture(find(textures, '#' + face['texture'].lstrip('#')))
    default = [16 - high[along_u] if back_u else low[along_u], 16 - high[along_v] if back_v else low[along_v],
               16 - low[along_u] if back_u else high[along_u], 16 - low[along_v] if back_v else high[along_v]]
    u1, v1, u2, v2 = face.get('uv', default)
    size, turns = len(pixels[0]), face.get('rotation', 0) // 90

    def cuts(axis):
        return sorted({low[axis], high[axis], *range(math.ceil(low[axis]), math.floor(high[axis]) + 1)})

    us, vs = cuts(along_u), cuts(along_v)
    opaque = []
    for j in range(len(vs) - 1):
        row = []
        for i in range(len(us) - 1):
            u = ((us[i] + us[i + 1]) / 2 - low[along_u]) / (high[along_u] - low[along_u])
            v = ((vs[j] + vs[j + 1]) / 2 - low[along_v]) / (high[along_v] - low[along_v])
            if back_u: u = 1 - u
            if back_v: v = 1 - v
            for _ in range(turns): u, v = v, 1 - u
            x, y = (min(size - 1, max(0, int((a + (b - a) * part) * size / 16))) for a, b, part in ((u1, u2, u), (v1, v2, v)))
            row.append(pixels[y][x] > 250)
        opaque.append(row)
    whole = all(map(all, opaque))
    boxes = []
    for j, row in enumerate(opaque):  # as few rectangles as easily possible
        for i in range(len(row)):
            if not row[i]: continue
            right = i
            while right < len(row) and row[right]: right += 1
            bottom = j
            while bottom < len(opaque) and all(opaque[bottom][i:right]): bottom += 1
            for y in range(j, bottom):
                for x in range(i, right): opaque[y][x] = False
            box = [0] * 6
            box[axis] = box[axis + 3] = (high if side in ('east', 'up', 'south') else low)[axis]
            box[along_u], box[along_u + 3], box[along_v], box[along_v + 3] = us[i], us[right], vs[j], vs[bottom]
            boxes.append(tuple(box))
    return boxes, whole


@lru_cache(None)
def model_boxes(path):
    """None: the block is not drawn from a model with elements"""
    textures, elements = model(path)
    if elements is None: return None
    result = []
    for element in elements:
        if element.get('rotation', {}).get('angle', 0): continue  # shortcut: rotated parts (plants, chains) are see-through, turn them if one ever closes a hull
        low, high = element['from'], element['to']
        faces = [face_boxes(low, high, side, face, textures) for side, face in element['faces'].items()
                 if all(low[a] < high[a] for a in SIDES[side][1:3])]
        if len(faces) == 6 and all(whole for _, whole in faces): result.append((*low, *high))
        else: result += [box for boxes, _ in faces for box in boxes]
    return result


def turn(box, x, y):
    x1, y1, z1, x2, y2, z2 = box
    for _ in range(x // 90): y1, z1, y2, z2 = z1, 16 - y2, z2, 16 - y1
    for _ in range(y // 90): x1, z1, x2, z2 = 16 - z2, x1, 16 - z1, x2
    return x1, y1, z1, x2, y2, z2


def matches(when, state):
    if 'OR' in when: return any(matches(part, state) for part in when['OR'])
    if 'AND' in when: return all(matches(part, state) for part in when['AND'])
    return all(state[key] in str(value).lower().split('|') for key, value in when.items())


def shape(block, state):
    path = ASSETS + 'blockstates/' + RENAMED.get(block, block) + '.json'
    if path not in files: return None  # an older client jar: HlcyOpaque takes the shape of the block
    data = json.loads(jar.read(path))
    if 'variants' in data:
        parts = [next(v for k, v in data['variants'].items() if all(state[p.split('=')[0]] == p.split('=')[1] for p in k.split(',') if p))]
    else:
        parts = [part['apply'] for part in data['multipart'] if matches(part.get('when', {}), state)]
    boxes = set()
    for part in parts:
        if isinstance(part, list): part = part[0]
        found = model_boxes(part['model'])
        if found is None: return None
        for box in found:
            box = tuple(min(16, max(0, v)) for v in turn(box, part.get('x', 0), part.get('y', 0)))
            if sum(box[a] < box[a + 3] for a in range(3)) >= 2: boxes.add(box)
    return FULL if FULL[0] in boxes else tuple(sorted(boxes))


shapes, blocks = {}, {}
for line in open(sys.argv[2]):
    block, properties = line.rstrip('\n').split('|')[:2]
    found = shape(block, dict(p.split('=') for p in properties.split(',') if p))
    if found is None: blocks[block] = None
    elif blocks.setdefault(block, []) is not None: blocks[block].append(shapes.setdefault(found, len(shapes)))
print('without a model:', *(b for b, s in blocks.items() if s is None))

with open(sys.argv[3], 'w', newline='\n') as out:
    for boxes in shapes: out.write(' '.join(','.join('%g' % v for v in box) for box in boxes) + '\n' if boxes else '-\n')
    out.write('\n')
    for block, states in blocks.items():
        if states is None: continue
        runs = []
        for s in states:
            if runs and runs[-1][0] == s: runs[-1][1] += 1
            else: runs.append([s, 1])
        out.write(block + ' ' + ' '.join('%d*%d' % tuple(r) if r[1] > 1 else str(r[0]) for r in runs) + '\n')
