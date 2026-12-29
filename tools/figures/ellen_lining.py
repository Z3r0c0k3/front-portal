"""One continuous, opaque petticoat fitted to the supplied dress in bind space."""
import numpy as np


def seam(vertices, faces, joints, weights, palette, rays):
    # At this height the skirt forms a continuous double wall. Intersect each
    # horizontal ray with the inner wall, ignoring buckles and the outer trim.
    center = np.array([0., 32.5, -.55])
    height = vertices[faces, 1]
    triangles = faces[(height.min(1) < center[1]) & (height.max(1) > center[1])]
    corners = vertices[triangles] - center
    # Barycentric weights must cancel both the height and lateral offset.
    lateral = corners[:, :, 2] * rays[:, None, 0:1] - corners[:, :, 0] * rays[:, None, 2:3]
    bary = np.cross(corners[:, :, 1], lateral)
    area = bary.sum(axis=2, keepdims=True)
    bary /= np.where(abs(area) > 1e-10, area, 1.)
    radius = np.einsum('rtc,tcd,rd->rt', bary, corners, rays)
    radius[(bary.min(2) < -1e-7) | (radius <= 0.) | (abs(area[:, :, 0]) <= 1e-10)] = np.inf
    hit = radius.argmin(1)
    row = np.arange(len(rays))
    r = radius[row, hit]
    assert np.all((r > 6.) & (r < 9.2)), "Dress seam missing or source geometry changed"

    # Blend the source triangle's skin before reducing to four glTF influences.
    influences = np.zeros((len(rays), len(palette)))
    selected = triangles[hit]
    np.add.at(influences, (row[:, None, None], joints[selected]),
              weights[selected] * bary[row, hit, :, None])
    # Tuck the join inside the fabric. Span steep creases between angular samples.
    return np.maximum.reduce([np.roll(r, 1), r, np.roll(r, -1)]) + .045, influences


def make_lining(vertices, faces, joints, weights, palette):
    count = 256
    angle = np.arange(count) * (2 * np.pi / count)
    x, z = np.cos(angle), np.sin(angle)
    rays = np.column_stack((x, np.zeros(count), z))
    rim, influences = seam(vertices, faces, joints, weights, palette, rays)

    # Follow the high cut at the sides and the different front and back lengths.
    bell = 6.48 + 1.25*x**2 + .23*(1-z)
    phase = 32*angle + .55*np.sin(8*angle)
    pleat = np.cos(phase) + .16*np.sin(2*phase)
    lift = 1.52*x**4 + .45*(1-z)
    hem = 28.94 + lift + .12*np.cos(16*angle) - .07*pleat
    edge = bell + .67 + .17*pleat
    # Linear RGB. Bake contact shadows into the gathers for the shadowless
    # mobile renderer. The two narrow ribbons follow the same folds as the cloth.
    graphite = np.array([.036, .035, .053])
    pewter = np.array([.14, .145, .175])
    garnet = np.array([.36, .022, .042])
    ivory = np.array([.78, .748, .70])
    light = .75 + .21*np.cos(phase - .65) + .04*np.cos(8*angle)
    rings, tints = [], []

    def ring(radius, height, tint, shade=1.):
        points = rays * np.asarray(radius)[..., None]
        points[:, 1] = height
        points[:, 2] -= .55
        rings.append(points)
        tints.append(np.broadcast_to(tint * np.asarray(shade)[..., None], (count, 3)))

    # Continuous foundation, gathered seam and a folded graphite flounce.
    ring(.43*bell, 31.18, graphite, .55)
    ring(.72*bell, 31.36 + .035*pleat, graphite, .85*light)
    ring(.82*bell, 31.42 + .09*pleat, graphite, light)
    ring(.85*bell, 31.33 + .1*pleat, pewter, light)
    ring(.86*bell, 31.32 + .1*pleat, graphite, .65*light)
    fold = bell - .13 + .12*pleat
    ring(fold-.32, 30.85 + .46*lift + .11*pleat, graphite, light)
    ring(fold-.09, hem+.79, pewter, .68*light)
    ring(fold, hem+.55, graphite, light)
    ring(fold+.09, hem+.51, pewter, light)
    ring(fold+.16, hem+.63, graphite, light)
    ring(fold+.22, hem+.93, graphite, .45*light)

    # A second scalloped flounce with a turned hem and narrow contrast piping.
    ring(edge-.39, hem+.70, pewter, .76*light)
    ring(edge-.22, hem+.38, ivory, .64*light)
    ring(edge-.15, hem+.22, ivory, light)
    ring(edge-.12, hem+.16, garnet, light)
    ring(edge-.09, hem+.10, garnet, light)
    ring(edge-.05, hem+.04, ivory, light)
    ring(edge+.04, hem, ivory, light)
    ring(edge+.11, hem+.055, ivory, light)
    ring(edge+.13, hem+.13, garnet, light)
    ring(edge+.13, hem+.19, garnet, light)
    ring(edge+.11, hem+.26, ivory, .88*light)
    ring(edge+.06, hem+.5, ivory, .63*light)
    ring(.46*edge+.54*rim, (hem+32.5)*.5, graphite, light)
    ring(rim, 32.5, graphite, .54*light)

    # Weld both ends of each ring. Accumulate area-weighted normals across the
    # wrap so there is no lighting seam at the first pleat.
    points = np.vstack(([0., 31.15, -.55], *rings))
    ids = np.arange(1, len(points)).reshape(-1, count)
    nxt = np.roll(ids, -1, axis=1)
    cap = np.stack((np.zeros(count, int), ids[0], nxt[0]), axis=1)
    strips = np.stack((ids[:-1], ids[1:], nxt[1:], ids[:-1], nxt[1:], nxt[:-1]), axis=2)
    triangles = np.vstack((cap, strips.reshape(-1, 3)))
    a, b, c = points[triangles].transpose(1, 0, 2)
    normals = np.zeros_like(points)
    np.add.at(normals, triangles, np.cross(b-a, c-a)[:, None, :])
    normals /= np.linalg.norm(normals, axis=1, keepdims=True)
    colors = np.column_stack((np.vstack((graphite*.55, *tints)), np.ones(len(points))))
    # Fade from the pelvis on the broad centre panel only. The narrow folds
    # must share the same four joints along each ray or they can invert.
    fixed = np.zeros(len(palette))
    fixed[palette.index(8)] = 1.
    skin = np.vstack((fixed, .57*fixed + .43*influences, influences))
    slots = np.argsort(-skin, axis=1, kind='stable')[:, :4]
    mix = np.maximum(0., np.take_along_axis(skin, slots, axis=1))
    mix /= mix.sum(axis=1, keepdims=True)
    slots[mix == 0.] = 0
    repeat = np.minimum(ids, ids[1])  # reuse the second ring's weights out to the seam
    mapping = np.r_[0, repeat.ravel()]
    assert len(points) <= 65535  # 0xffff is reserved for primitive restart.
    return points, normals, colors, slots[mapping], mix[mapping], triangles.ravel()
