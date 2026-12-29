"""Fit the outer dress and bake its cloth shading in the supplied LD bind pose."""
import struct
import zlib

import numpy as np
from scipy.sparse import coo_matrix
from scipy.sparse.csgraph import connected_components


def islands(attributes, faces):
    _, welded = np.unique(attributes.round(4), axis=0, return_inverse=True)
    triangles = welded[faces]
    edges = (triangles.ravel(), triangles[:, [1, 2, 0]].ravel())
    graph = coo_matrix((np.ones(triangles.size, bool), edges), shape=(welded.max()+1,)*2)
    return connected_components(graph, directed=False)[1][welded]

def panels(points, uv, faces):
    # Rejoin hard normals but keep UV cuts at buckles, straps and trim.
    parts = islands(np.column_stack((points, uv)), faces)
    # One vertex per UV island of the supplied export, with counts to catch
    # accidental source changes before they can affect other materials.
    def piece(count, *seeds):
        match = np.isin(parts, parts[list(seeds)])
        assert match.sum() == count, 'Unexpected dress topology'
        return match

    jacket = piece(1941, 9192, 9474, 9139, 9411)
    sleeves = piece(864, 25601, 23607)
    skirt = piece(1390, 13447, 17740, 809, 13553, 20218)
    apron = piece(254, 739)
    cuffs = piece(255, 28137, 29617)
    return jacket, sleeves, skirt, apron, cuffs


def ramp(t):
    t = np.clip(t, 0., 1.)
    return t*t*(3.-2.*t)


def drape(points):
    x, y, z = points.T
    # Radiate the gathers from the waistband. Leave every triangle crossing
    # the lining join at Y=32.5 stationary, including its upper vertices.
    angle = np.arctan2(.82*x, z+.55)
    phase = 14*angle + .48*np.sin(4*angle) + .13*(y-38)
    skirt = np.cos(phase) - .22*np.cos(2*phase)
    bell = .12*skirt*ramp((y-34.3)/1.8)*ramp((42.4-y)/5.)*ramp((np.hypot(x, z+.55)-1.)/2.6)
    offset = np.column_stack((bell*np.sin(angle), np.zeros(len(x)), bell*np.cos(angle)))

    # Gather the puff sleeves along the local arm axis, easing to zero at
    # the shoulder and band. Both sides share the same cutting pattern.
    u, v = abs(x)-3.8, y-49.74
    along = .65*u - .76*v
    phi = np.arctan2(z+1.15, .76*u+.65*v)
    fold = np.cos(8*phi+.72*along+.52*np.sin(3*phi))
    gather = ramp((along+.35)/1.7)*ramp((3.25-along)/1.1)*ramp((abs(x)-3.4)/.9)
    gather *= ramp((51.45-y)/.85)*ramp((np.hypot(z+1.15, .76*u+.65*v)-.6)/.85)
    puff = .107*gather*(fold-.23*np.cos(16*phi+1.44*along))
    offset += puff[:, None]*np.column_stack((np.sign(x)*.76*np.cos(phi), .65*np.cos(phi), np.sin(phi)))
    return offset, skirt, fold, gather


def tailor(points, normals, uv, faces):
    jacket, sleeves, skirt, apron, cuffs = panels(points, uv, faces)
    cloth = jacket | sleeves | skirt | apron | cuffs
    # Move sewn-on piping with the fabric, including both sides of a UV cut.
    garment = islands(points, faces)
    move = garment == garment[739]
    assert move.sum() == 14288 and not move[5653]  # keep tail separate
    p = points[move].astype(float)
    delta, pleat, fold, gather = drape(p)

    # Transform the authored normals by the inverse transpose of the local
    # deformation. Recomputing triangle normals would lose smooth UV seams.
    jac = np.broadcast_to(np.eye(3), (len(p), 3, 3)).copy()
    for i, step in enumerate(np.eye(3)*.001):
        jac[:, :, i] += (drape(p+step)[0]-drape(p-step)[0])/.002
    assert np.linalg.det(jac).min() > .5
    n = np.linalg.solve(jac.transpose(0, 2, 1), normals[move, :, None])[:, :, 0]
    normals[move] = n/np.linalg.norm(n, axis=1, keepdims=True)

    def area_vectors():
        a, b, c = points[faces].transpose(1, 0, 2)
        return np.cross(b-a, c-a)

    original = area_vectors()
    points[move] += delta
    assert np.all((original*area_vectors()).sum(1) >= 0), 'Inverted dress triangle'

    # Contact shade in the creases and at the belt, shoulder and cuff seams.
    # The mobile lighting setup has no shadow pass. COLOR_0 is linear RGBA.
    y = points[:, 1]
    light = np.ones(len(points))
    light[move] -= .20*gather*(1-fold)*sleeves[move]
    light[move] -= (.155-.12*pleat)*ramp((42.6-y[move])/1.1)*(apron | skirt)[move]
    light[apron | skirt] *= 1.-.29*ramp((y[apron | skirt]-41.)/1.4)
    light[jacket] -= .22*ramp((46.-y[jacket])/1.2) + .15*ramp((y[jacket]-48.7)/1.6)
    light[cuffs] -= .1
    light[~cloth] = 1.
    assert np.all((0. <= light) & (light <= 1.))
    color = np.full((len(points), 4), 255, dtype=np.uint8)
    color[:, :3] = np.rint(255*light[:, None])

    # UV1 reserves a neutral swatch for everything sharing the draw call
    # except fabric. Keep the original diffuse atlas and UV0 untouched.
    detail = np.full_like(uv, .96875)
    detail[cloth] = uv[cloth]*.875 + .03125
    return color, np.rint(detail*65535).astype('<u2')


def twill():
    """A mipmapped diagonal weave. R = occlusion, G = roughness, B = metal."""
    y, x = np.indices((512, 512))
    warp = np.cos(x*np.pi/2)
    weft = np.cos(y*np.pi/2)
    over = (x//4 - y//4) % 4 < 2
    yarn = np.where(over, warp, weft)
    rib = np.cos((x-y)*np.pi/8)
    rgb = np.zeros((512, 512, 3), np.uint8)
    rgb[:, :, 0] = np.rint(224 + 18*yarn + 13*rib)
    rgb[:, :, 1] = np.rint(206 - 26*yarn - 16*rib)
    rgb[480:, 480:] = [255, 255, 0]

    # Encode the linear material channels without a colour profile.
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag+data))

    scanlines = b''.join(b'\0'+row.tobytes() for row in rgb)
    header = struct.pack('>2I5B', 512, 512, 8, 2, 0, 0, 0)
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header) +
            chunk(b'IDAT', zlib.compress(scanlines, 9)) + chunk(b'IEND', b''))
