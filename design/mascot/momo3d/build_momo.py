#!/usr/bin/env python3
"""3D 墨墨 v2：汤姆猫体态 + 应用图标级 1:1 头部复刻，保留深靛配色/金色四芒星/粉色肉垫。

Blender 4.5 headless:
    blender -b --python build_momo.py
支持环境变量 MOMO_FAST=1 只渲染正视与头部正交图用于快速迭代。
"""
import bpy, math, os, sys, json, random
from mathutils import Vector, Matrix, Euler
from pathlib import Path

HERE = Path(__file__).resolve().parent
TEX = HERE / "textures"
OUT_GLB = HERE / "momo.glb"
OUT_BLEND = HERE / "momo.blend"
FPS = 30
FAST = os.environ.get("MOMO_FAST") == "1"

# ---------------------------------------------------------------- cleanup
bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.render.fps = FPS
scene.unit_settings.system = 'METRIC'

rig = None
HEAD_OBJS = []
MATS = {}

# ---------------------------------------------------------------- icon geometry constants
# 来自 analyze_icon_head.py 对 foreground_raw.png（1024）的测量
ICON_CX = 506.0          # 头部中线
ICON_CHIN = 718.0        # 下巴底（图标中藏在盒沿后，测量得出）
HEAD_WIDTH_PX = 760.0
S = 1.26 / HEAD_WIDTH_PX  # 1px = 0.001658 m
Z0 = 1.075                # 下巴底世界高度（下压与胸口自然重叠，去掉脖子）
BOX_X = 0.90


def px2x(px):
    return (px - ICON_CX) * S


def py2z(py):
    return Z0 + (ICON_CHIN - py) * S


def head_w(d, py=None):  # placeholder replaced below
    raise NotImplementedError


HEAD_PROFILE_PX = [
    (228, 0), (236, 38), (246, 78), (260, 118), (280, 158), (300, 204), (320, 235),
    (345, 272), (370, 289), (390, 303), (410, 322), (430, 337), (450, 345), (470, 351), (510, 365), (550, 374),
    (590, 378), (625, 373), (650, 361), (675, 342), (695, 302), (710, 238), (718, 152), (723, 40),
]


def interp_table(tab, x):
    """单调分段三次 Hermite（PCHIP 思路）：C1 平滑且不产生余弦台阶。"""
    if x <= tab[0][0]:
        return tab[0][1]
    if x >= tab[-1][0]:
        return tab[-1][1]
    n = len(tab)
    h = [tab[i + 1][0] - tab[i][0] for i in range(n - 1)]
    d = [(tab[i + 1][1] - tab[i][1]) / h[i] for i in range(n - 1)]
    m = [0.0] * n
    m[0] = d[0]
    m[-1] = d[-1]
    for i in range(1, n - 1):
        if d[i - 1] * d[i] <= 0:
            m[i] = 0.0
        else:
            w1 = 2 * h[i] + h[i - 1]
            w2 = h[i] + 2 * h[i - 1]
            m[i] = (w1 + w2) / (w1 / d[i - 1] + w2 / d[i])
    for i in range(n - 1):
        if x <= tab[i + 1][0]:
            t = (x - tab[i][0]) / h[i]
            t2, t3 = t * t, t * t * t
            h00 = 2 * t3 - 3 * t2 + 1
            h10 = t3 - 2 * t2 + t
            h01 = -2 * t3 + 3 * t2
            h11 = t3 - t2
            return h00 * tab[i][1] + h10 * h[i] * m[i] + h01 * tab[i + 1][1] + h11 * h[i] * m[i + 1]
    return tab[-1][1]


def head_profile(z):
    """按图标实测轮廓表（钟形头顶 + 宽圆颊 + 圆下巴）给出半宽 w 与半深 d（米）。"""
    py = ICON_CHIN - (z - Z0) / S
    w_px = interp_table(HEAD_PROFILE_PX, py)
    w = max(0.004, w_px * S)
    d = 0.085 + 0.335 * (min(1.0, w / 0.63)) ** 0.52
    return w, d


def head_surface_y(x, z):
    w, d = head_profile(z)
    q = max(0.0, 1.0 - (x / w) ** 2)
    return -d * math.sqrt(q)


def surface_yaw(x, z):
    w, d = head_profile(z)
    q = max(-0.98, min(0.98, x / w))
    phi = math.asin(q)
    nx = math.sin(phi) / w
    ny = -math.cos(phi) / d
    return math.degrees(math.atan2(nx, -ny))


def surf_pt(px, py, offset=0.012):
    x, z = px2x(px), py2z(py)
    return (x, head_surface_y(x, z) - offset, z)


def dome_front_py(px):
    """头顶外轮廓在给定 x 处的像素 y（用于马卡龙边沿光带）。"""
    target = abs(px - ICON_CX)
    best = 228.0
    for i in range(0, 500):
        py = 228.0 + i * 0.5
        if interp_table(HEAD_PROFILE_PX, py) >= target:
            best = py
            break
    return best


# ---------------------------------------------------------------- materials
def new_mat(name, color=(1, 1, 1, 1), rough=0.5, metal=0.0, emission=None, emit_strength=0.0,
            texture=None, alpha=False, coat=0.0, sheen=0.0):
    mat = bpy.data.materials.new(name)
    mat.use_nodes = True
    nt = mat.node_tree
    bsdf = nt.nodes.get("Principled BSDF")
    bsdf.inputs["Base Color"].default_value = color
    bsdf.inputs["Roughness"].default_value = rough
    bsdf.inputs["Metallic"].default_value = metal
    if coat:
        bsdf.inputs["Coat Weight"].default_value = coat
    if sheen:
        bsdf.inputs["Sheen Weight"].default_value = sheen
    if emission is not None:
        bsdf.inputs["Emission Color"].default_value = (*emission[:3], 1)
        bsdf.inputs["Emission Strength"].default_value = emit_strength
    if texture is not None:
        img = bpy.data.images.load(str(TEX / texture), check_existing=True)
        tex = nt.nodes.new("ShaderNodeTexImage")
        tex.image = img
        tex.interpolation = 'Linear'
        nt.links.new(tex.outputs["Color"], bsdf.inputs["Base Color"])
        if emission is not None:
            nt.links.new(tex.outputs["Color"], bsdf.inputs["Emission Color"])
        if alpha:
            nt.links.new(tex.outputs["Alpha"], bsdf.inputs["Alpha"])
            if hasattr(mat, "surface_render_method"):
                mat.surface_render_method = 'BLENDED'
            mat.use_backface_culling = False
    return mat


def make_materials():
    return {
        "fur_head": new_mat("MomoFurHead", texture="fur_head.png", rough=0.56, sheen=0.22),
        "fur_body": new_mat("MomoFurBody", texture="fur_body.png", rough=0.58, sheen=0.22),
        "fur": new_mat("MomoFur", texture="fur.png", rough=0.56, sheen=0.22),
        "eye_l": new_mat("MomoEyeL", texture="eye_l.png", rough=0.32, coat=0.2, emission=(1, 1, 1), emit_strength=1.15),
        "eye_r": new_mat("MomoEyeR", texture="eye_r.png", rough=0.32, coat=0.2, emission=(1, 1, 1), emit_strength=1.15),
        "inner_l": new_mat("MomoInnerEarL", texture="inner_ear_left.png", rough=0.58, sheen=0.25, emission=(1, 0.6, 0.75), emit_strength=0.10),
        "inner_r": new_mat("MomoInnerEarR", texture="inner_ear_right.png", rough=0.58, sheen=0.25, emission=(0.8, 0.6, 1.0), emit_strength=0.10),
        "blush": new_mat("MomoBlush", texture="blush.png", rough=0.9, alpha=True, emission=(1, 0.5, 0.65), emit_strength=0.08),
        "nose": new_mat("MomoNose", color=(0.95, 0.42, 0.53, 1), rough=0.28, coat=0.35),
        "tongue": new_mat("MomoTongue", color=(0.93, 0.34, 0.41, 1), rough=0.36, coat=0.2),
        "pink": new_mat("MomoPink", color=(0.94, 0.44, 0.57, 1), rough=0.36, coat=0.22),
        "pink_soft": new_mat("MomoPinkSoft", color=(0.90, 0.46, 0.59, 1), rough=0.45, coat=0.15),
        "whisker": new_mat("MomoWhisker", color=(0.085, 0.07, 0.17, 1), rough=0.55),
        "line": new_mat("MomoLine", color=(0.045, 0.035, 0.105, 1), rough=0.5),
        "brow": new_mat("MomoBrow", color=(0.065, 0.050, 0.135, 1), rough=0.6),
        "gold": new_mat("MomoGold", color=(1.0, 0.62, 0.17, 1), rough=0.28, metal=0.55,
                        emission=(1.0, 0.48, 0.10), emit_strength=0.38, coat=0.2),
        "gold_bright": new_mat("MomoGoldBright", color=(1.0, 0.78, 0.34, 1), rough=0.24, metal=0.35,
                               emission=(1.0, 0.58, 0.16), emit_strength=0.7),
        "rim_peach": new_mat("MomoRimPeach", color=(1.0, 0.34, 0.30, 1), rough=0.42,
                             emission=(1.0, 0.34, 0.30), emit_strength=0.5),
        "rim_pink": new_mat("MomoRimPink", color=(1.0, 0.36, 0.62, 1), rough=0.42,
                            emission=(1.0, 0.36, 0.6), emit_strength=0.28),
        "rim_lilac": new_mat("MomoRimLilac", color=(0.50, 0.30, 1.0, 1), rough=0.42,
                             emission=(0.42, 0.28, 1.0), emit_strength=0.5),
        "rim_cyan": new_mat("MomoRimCyan", color=(0.16, 0.54, 1.0, 1), rough=0.42,
                            emission=(0.16, 0.48, 1.0), emit_strength=0.5),
        "box": new_mat("MomoBox", color=(0.022, 0.02, 0.065, 1), rough=0.34, metal=0.15, coat=0.25),
        "lid": new_mat("MomoLid", color=(0.040, 0.036, 0.115, 1), rough=0.30, metal=0.15, coat=0.3),
        "trim": new_mat("MomoTrim", color=(0.28, 0.24, 0.66, 1), rough=0.24, metal=0.5, coat=0.2),
        "trim_pink": new_mat("MomoTrimPink", color=(0.92, 0.50, 0.68, 1), rough=0.3, metal=0.3,
                             emission=(0.9, 0.3, 0.5), emit_strength=0.35, coat=0.2),
        "glow": new_mat("MomoGlow", color=(1.0, 0.58, 0.16, 1), rough=0.5,
                        emission=(1.0, 0.50, 0.12), emit_strength=4.8),
    }


# ---------------------------------------------------------------- geometry helpers
def select_only(obj):
    bpy.ops.object.select_all(action='DESELECT')
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj


def apply_transforms(obj):
    select_only(obj)
    bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)


def smooth_obj(obj):
    for p in obj.data.polygons:
        p.use_smooth = True


def bind(obj, bone):
    vg = obj.vertex_groups.new(name=bone)
    vg.add(list(range(len(obj.data.vertices))), 1.0, 'REPLACE')
    mod = obj.modifiers.new("Armature", 'ARMATURE')
    mod.object = rig


def bind_weights(obj, weight_fn):
    groups = {}
    for v in obj.data.vertices:
        ws = weight_fn(v.co)
        tot = sum(ws.values()) or 1.0
        for bn, w in ws.items():
            if w <= 1e-5:
                continue
            if bn not in groups:
                groups[bn] = obj.vertex_groups.new(name=bn)
            groups[bn].add([v.index], w / tot, 'REPLACE')
    mod = obj.modifiers.new("Armature", 'ARMATURE')
    mod.object = rig


def recalc_normals(obj):
    select_only(obj)
    bpy.ops.object.mode_set(mode='EDIT')
    bpy.ops.mesh.select_all(action='SELECT')
    bpy.ops.mesh.normals_make_consistent(inside=False)
    bpy.ops.object.mode_set(mode='OBJECT')


def finish(obj, bone, mat, smooth=True, bevel=None, subsurf=None, head=False, no_bind=False):
    if bevel:
        mod = obj.modifiers.new("Bevel", 'BEVEL')
        mod.width = bevel[0]
        mod.segments = bevel[1]
        mod.limit_method = 'ANGLE'
        mod.angle_limit = math.radians(40)
        bpy.context.view_layer.objects.active = obj
        bpy.ops.object.modifier_apply(modifier=mod.name)
    if subsurf:
        mod = obj.modifiers.new("Subsurf", 'SUBSURF')
        mod.levels = subsurf
        mod.render_levels = subsurf
        bpy.context.view_layer.objects.active = obj
        bpy.ops.object.modifier_apply(modifier=mod.name)
    if smooth:
        smooth_obj(obj)
    obj.data.materials.append(mat)
    if not no_bind:
        bind(obj, bone)
    if head:
        HEAD_OBJS.append(obj)
    return obj


def add_sphere(name, loc, radii, bone, mat, rot=(0, 0, 0), segs=32, rings=18, subsurf=None, head=False):
    bpy.ops.mesh.primitive_uv_sphere_add(segments=segs, ring_count=rings, radius=1.0, location=loc)
    obj = bpy.context.object
    obj.name = name
    obj.scale = radii
    obj.rotation_euler = [math.radians(a) for a in rot]
    apply_transforms(obj)
    return finish(obj, bone, mat, subsurf=subsurf, head=head)


def add_capsule(name, p1, p2, r1, r2, bone, mat, segs=28, rings=16, head=False):
    """沿 p1→p2 的锥形圆头胶囊（椭球拉长再按轴向渐变半径）。"""
    p1, p2 = Vector(p1), Vector(p2)
    axis = p2 - p1
    L = axis.length
    d = axis.normalized()
    bpy.ops.mesh.primitive_uv_sphere_add(segments=segs, ring_count=rings, radius=1.0)
    obj = bpy.context.object
    obj.name = name
    half = L / 2.0
    extra = 0.55
    for v in obj.data.vertices:
        t = (v.co.z + 1.0) / 2.0
        rad = r1 + (r2 - r1) * t
        v.co.x *= rad
        v.co.y *= rad
        v.co.z = v.co.z * (half + (r1 + r2) * 0.5 * extra)
    q = Vector((0, 0, 1)).rotation_difference(d)
    obj.rotation_mode = 'QUATERNION'
    obj.rotation_quaternion = q
    obj.location = (p1 + p2) / 2.0
    apply_transforms(obj)
    return finish(obj, bone, mat, head=head)


def add_cube(name, loc, size, bone, mat, rot=(0, 0, 0), bevel=(0.04, 4), segs=32):
    bpy.ops.mesh.primitive_cube_add(size=1.0, location=loc)
    obj = bpy.context.object
    obj.name = name
    obj.scale = size
    obj.rotation_euler = [math.radians(a) for a in rot]
    apply_transforms(obj)
    return finish(obj, bone, mat, bevel=bevel)


def add_tube(name, points, radii, bevel, bone, mat, res_u=14, bevel_res=6, head=False, close=False):
    cu = bpy.data.curves.new(name, 'CURVE')
    cu.dimensions = '3D'
    cu.resolution_u = res_u
    cu.bevel_depth = bevel
    cu.bevel_resolution = bevel_res
    spline = cu.splines.new('BEZIER')
    spline.bezier_points.add(len(points) - 1)
    for bp, p, r in zip(spline.bezier_points, points, radii):
        bp.co = Vector(p)
        bp.radius = r
        bp.handle_left_type = 'AUTO'
        bp.handle_right_type = 'AUTO'
    spline.use_cyclic_u = close
    obj = bpy.data.objects.new(name, cu)
    bpy.context.collection.objects.link(obj)
    select_only(obj)
    bpy.ops.object.convert(target='MESH')
    obj = bpy.context.object
    apply_transforms(obj)
    return finish(obj, bone, mat, head=head)


def add_uv_mesh(name, verts, faces, uvs, bone, mat, smooth=True, head=False, no_bind=False):
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(verts, [], faces)
    mesh.update()
    uv_layer = mesh.uv_layers.new(name="UVMap")
    for poly in mesh.polygons:
        for li in poly.loop_indices:
            vi = mesh.loops[li].vertex_index
            uv_layer.data[li].uv = uvs[vi]
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    recalc_normals(obj)
    return finish(obj, bone, mat, smooth=smooth, head=head, no_bind=no_bind)


def smooth_closed_poly(pts, sub=6):
    """闭合 Catmull-Rom 平滑像素多边形（用于耳朵/内耳圆润轮廓）。"""
    P = [Vector((p[0], p[1])) for p in pts]
    n = len(P)
    out = []
    for i in range(n):
        p0, p1, p2, p3 = P[(i - 1) % n], P[i], P[(i + 1) % n], P[(i + 2) % n]
        for j in range(sub):
            t = j / sub
            t2, t3 = t * t, t * t * t
            q = 0.5 * ((2 * p1) + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2 + (-p0 + 3 * p1 - 3 * p2 + p3) * t3)
            out.append((q.x, q.y))
    return out


def add_extruded_poly(name, pts_px, y_front, thickness, mat, bone, bevel=(0.02, 3), uv_mode="head", head=True):
    """把图标像素轮廓挤出成有厚度的耳朵/内耳片，正面朝 -Y。"""
    n = len(pts_px)
    xs = [p[0] for p in pts_px]; ys = [p[1] for p in pts_px]
    minx, maxx, miny, maxy = min(xs), max(xs), min(ys), max(ys)
    verts = []
    uvs = []
    for yy in (y_front, y_front + thickness):
        for px, py in pts_px:
            verts.append((px2x(px), yy, py2z(py)))
            if uv_mode == "head":
                u = (px - 123.0) / (906.0 - 123.0)
                v = (ICON_CHIN - py) / (ICON_CHIN - 91.0)
            else:
                u = (px - minx) / max(1.0, maxx - minx)
                v = (maxy - py) / max(1.0, maxy - miny)
            uvs.append((u, v))
    faces = [tuple(range(n)), tuple(range(n, 2 * n))[::-1]]
    for i in range(n):
        j = (i + 1) % n
        faces.append((i, j, n + j, n + i))
    obj = add_uv_mesh(name, verts, faces, uvs, bone, mat, smooth=True, head=head)
    if bevel:
        mod = obj.modifiers.new("Bevel", 'BEVEL')
        mod.width = bevel[0]
        mod.segments = bevel[1]
        mod.limit_method = 'ANGLE'
        mod.angle_limit = math.radians(35)
        bpy.context.view_layer.objects.active = obj
        bpy.ops.object.modifier_apply(modifier=mod.name)
        smooth_obj(obj)
    return obj


def add_dome_disc(name, cx_px, cy_px, rx_px, rz_px, mat, bone, yaw_deg=0, y_extra=0.010, rings=10, segs=48,
                  dome=0.032, rim_back=0.026, yaw_override=None, head=True, front=None):
    """正面朝 -Y 的微凸椭圆片（眼睛/腮红），UV 0..1 铺满贴图。"""
    x0, z0 = px2x(cx_px), py2z(cy_px)
    yaw = surface_yaw(x0, z0) if yaw_override is None else yaw_override
    rx = rx_px * S
    rz = rz_px * S
    if front is None:
        y0 = head_surface_y(x0, z0) - y_extra
    else:
        y0 = front
    verts = [(0.0, -dome, 0.0)]
    uvs = [(0.5, 0.5)]
    for ri in range(1, rings + 1):
        r = ri / rings
        for si in range(segs):
            a = 2 * math.pi * si / segs
            x = rx * r * math.cos(a)
            z = rz * r * math.sin(a)
            y = rim_back * (r ** 2.0) - dome * (1.0 - r * r)
            verts.append((x, y, z))
            uvs.append((0.5 + 0.5 * r * math.cos(a), 0.5 + 0.5 * r * math.sin(a)))
    faces = []
    for si in range(segs):
        faces.append((0, 1 + si, 1 + (si + 1) % segs))
    for ri in range(1, rings):
        base0 = 1 + (ri - 1) * segs
        base1 = 1 + ri * segs
        for si in range(segs):
            a = base0 + si; b = base0 + (si + 1) % segs
            c = base1 + (si + 1) % segs; d_ = base1 + si
            faces.append((a, d_, c, b))
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(verts, [], faces)
    mesh.update()
    uv_layer = mesh.uv_layers.new(name="UVMap")
    for poly in mesh.polygons:
        for li in poly.loop_indices:
            uv_layer.data[li].uv = uvs[mesh.loops[li].vertex_index]
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    obj.location = (x0, y0, z0)
    obj.rotation_euler = (0, 0, math.radians(yaw))
    apply_transforms(obj)
    recalc_normals(obj)
    return finish(obj, bone, mat, smooth=True, head=head)


def add_heart(name, center, rx, rz, thickness, mat, bone, head=True):
    n = 48
    pts = []
    raw = []
    for i in range(n):
        t = 2 * math.pi * i / n
        x = 16 * math.sin(t) ** 3
        z = 13 * math.cos(t) - 5 * math.cos(2 * t) - 2 * math.cos(3 * t) - math.cos(4 * t)
        raw.append((x, z))
    mx = max(abs(p[0]) for p in raw)
    minz = min(p[1] for p in raw); maxz = max(p[1] for p in raw)
    for (x, z) in raw:
        pts.append((x / mx * rx, ((z - (minz + maxz) / 2) / ((maxz - minz) / 2)) * rz))
    verts = []
    for yy in (-thickness / 2, thickness / 2):
        for (px, pz) in pts:
            verts.append((center[0] + px, center[1] + yy, center[2] + pz))
    faces = []
    for i in range(1, n - 1):
        faces.append((0, i, i + 1))
        faces.append((n, n + i + 1, n + i))
    for i in range(n):
        j = (i + 1) % n
        faces.append((i, j, n + j, n + i))
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(verts, [], faces)
    mesh.update()
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    recalc_normals(obj)
    # 微凸：正面顶点往 -Y 顶一点
    for v in obj.data.vertices:
        if v.index < n:
            k = 1.0 - min(1.0, (v.co.x - center[0]) ** 2 / (rx * rx) + (v.co.z - center[2]) ** 2 / (rz * rz))
            v.co.y -= 0.012 * max(0.0, k) ** 0.7
    mesh.update()
    return finish(obj, bone, mat, bevel=(0.008, 2), head=head)


def add_star(name, center, outer, inner, thickness, bone, mat, cross=False, rot=(0, 0, 0), aspect=(1.0, 1.0)):
    objs = []
    for axis in (("xz", "yz") if cross else ("xz",)):
        pts2 = []
        for i in range(8):
            a = math.pi / 2 + i * math.pi / 4
            r = outer if i % 2 == 0 else inner
            pts2.append((math.cos(a) * r * aspect[0], math.sin(a) * r * aspect[1]))
        n = len(pts2)
        verts = []
        for yy in (-thickness / 2, thickness / 2):
            for (px, pz) in pts2:
                verts.append((px, yy, pz) if axis == 'xz' else (yy, px, pz))
        faces = []
        for side in range(2):
            base = side * n
            for i in range(1, n - 1):
                faces.append((base, base + i, base + i + 1))
        for i in range(n):
            j = (i + 1) % n
            faces.append((i, j, n + j, n + i))
        mesh = bpy.data.meshes.new(name + "_" + axis)
        mesh.from_pydata(verts, [], faces)
        mesh.update()
        obj = bpy.data.objects.new(name + "_" + axis, mesh)
        bpy.context.collection.objects.link(obj)
        obj.location = center
        obj.rotation_euler = [math.radians(a) for a in rot]
        apply_transforms(obj)
        recalc_normals(obj)
        finish(obj, bone, mat, bevel=(min(thickness * 0.28, 0.012), 2), smooth=False)
        objs.append(obj)
    return objs


# ---------------------------------------------------------------- rig
BONES = {}


def make_rig():
    global rig
    arm = bpy.data.armatures.new("MomoArmature")
    rig = bpy.data.objects.new("MomoRig", arm)
    bpy.context.collection.objects.link(rig)
    bpy.context.view_layer.objects.active = rig
    rig.select_set(True)
    bpy.ops.object.mode_set(mode='EDIT')
    eb = arm.edit_bones

    def bone(name, head, tail, parent=None):
        b = eb.new(name)
        b.head = Vector(head)
        b.tail = Vector(tail)
        if parent:
            b.parent = eb[parent]
        b.use_connect = False
        BONES[name] = (Vector(head), Vector(tail))
        return b

    bone("Root", (0, 0, 0), (0, 0, 0.25))
    bone("CatRoot", (0, 0, 0), (0, 0, 0.25), "Root")
    bone("Pelvis", (0, 0, 0.55), (0, 0, 0.70), "CatRoot")
    bone("Spine", (0, 0, 0.70), (0, 0, 0.90), "Pelvis")
    bone("Chest", (0, 0, 0.88), (0, 0, 1.10), "Spine")
    bone("Head", (0, 0, 1.12), (0, 0, 1.68), "Chest")
    bone("EarL", (px2x(400), 0.0, py2z(310)), (px2x(305), 0.0, py2z(100)), "Head")
    bone("EarR", (px2x(650), 0.0, py2z(310)), (px2x(855), 0.0, py2z(180)), "Head")
    # 手臂：肩 → 肘 → 腕 → 手
    bone("UpperArmL", (-0.235, 0.0, 0.985), (-0.345, 0.0, 0.765), "Chest")
    bone("ForearmL", (-0.345, 0.0, 0.765), (-0.425, -0.015, 0.50), "UpperArmL")
    bone("HandL", (-0.425, -0.015, 0.50), (-0.455, -0.045, 0.32), "ForearmL")
    bone("UpperArmR", (0.235, 0.0, 0.985), (0.345, 0.0, 0.765), "Chest")
    bone("ForearmR", (0.345, 0.0, 0.765), (0.425, -0.015, 0.50), "UpperArmR")
    bone("HandR", (0.425, -0.015, 0.50), (0.455, -0.045, 0.32), "ForearmR")
    # 腿：髋 → 膝 → 踝 → 脚
    bone("ThighL", (-0.145, 0.0, 0.56), (-0.16, -0.005, 0.33), "Pelvis")
    bone("ShinL", (-0.16, -0.005, 0.33), (-0.16, 0.0, 0.10), "ThighL")
    bone("FootL", (-0.16, 0.0, 0.10), (-0.16, -0.24, 0.06), "ShinL")
    bone("ThighR", (0.145, 0.0, 0.56), (0.16, -0.005, 0.33), "Pelvis")
    bone("ShinR", (0.16, -0.005, 0.33), (0.16, 0.0, 0.10), "ThighR")
    bone("FootR", (0.16, 0.0, 0.10), (0.16, -0.24, 0.06), "ShinR")
    # 尾巴三节
    bone("Tail1", (0.04, 0.16, 0.56), (0.20, 0.30, 0.53), "Pelvis")
    bone("Tail2", (0.20, 0.30, 0.53), (0.39, 0.34, 0.72), "Tail1")
    bone("Tail3", (0.39, 0.34, 0.72), (0.40, 0.22, 1.06), "Tail2")
    bone("Star", (0, -0.19, 0.86), (0, -0.28, 0.86), "Chest")
    # 魔盒
    bone("BoxRoot", (BOX_X, 0, 0), (BOX_X, 0, 0.30), "Root")
    bone("BoxLid", (BOX_X, 0.16, 0.34), (BOX_X, 0.16, 0.56), "BoxRoot")
    bone("BoxStar", (BOX_X, 0, 0.18), (BOX_X, 0, 0.40), "BoxRoot")
    bpy.ops.object.mode_set(mode='OBJECT')
    for pb in rig.pose.bones:
        pb.rotation_mode = 'QUATERNION'


# ---------------------------------------------------------------- head (icon 1:1)
def build_head():
    # 1) 头部主壳：按图标轮廓逐层放样的枕形
    N, M = 58, 64
    z_bot = Z0 - 0.004
    z_top = py2z(228.0) + 0.010
    verts, uvs = [], []
    # bottom pole
    verts.append((0.0, 0.0, z_bot)); uvs.append((0.5, 0.0))
    ring_start = 1
    for i in range(1, N):
        u = i / N
        z = z_bot + (z_top - z_bot) * u
        w, d = head_profile(z)
        for k in range(M):
            phi = -math.pi + 2 * math.pi * k / M
            x = w * math.sin(phi)
            y = -d * math.cos(phi)
            verts.append((x, y, z))
            uvs.append((phi / (2 * math.pi) + 0.5, u))
    top_idx = len(verts)
    verts.append((0.0, 0.0, z_top + 0.004)); uvs.append((0.5, 1.0))
    faces = []
    for k in range(M):
        faces.append((0, ring_start + k, ring_start + (k + 1) % M))
    for i in range(N - 2):
        r0 = ring_start + i * M
        r1 = r0 + M
        for k in range(M):
            k2 = (k + 1) % M
            faces.append((r0 + k, r1 + k, r1 + k2, r0 + k2))
    last_ring = ring_start + (N - 2) * M
    for k in range(M):
        faces.append((last_ring + k, top_idx, last_ring + (k + 1) % M))
    head = add_uv_mesh("Head", verts, faces, uvs, "Head", MATS["fur_head"], smooth=True, head=True)

    # 2) 眼睛：按图标坐标/比例（左 190×195，右 202×202，右眼低 48.5px）
    add_dome_disc("EyeL", 328.0, 476.5, 95.0, 97.5, MATS["eye_l"], "Head",
                  dome=0.016, rim_back=0.004, y_extra=0.022)
    add_dome_disc("EyeR", 668.0, 525.0, 101.0, 101.0, MATS["eye_r"], "Head",
                  dome=0.016, rim_back=0.004, y_extra=0.022)

    # 3) 眉毛
    for name, pts in [
        ("BrowL", [(360, 304), (378, 311), (401, 323), (425, 338)]),
        ("BrowR", [(592, 362), (613, 359), (641, 360), (668, 366)]),
    ]:
        wpts = [surf_pt(px, py, 0.022) for px, py in pts]
        add_tube(name, wpts, [0.55, 1.0, 1.0, 0.55], 0.020, "Head", MATS["brow"], head=True)

    # 4) 腮红
    add_dome_disc("BlushL", 239.0, 578.0, 86.0, 72.0, MATS["blush"], "Head",
                  rings=4, segs=40, dome=0.006, rim_back=0.0, head=True)
    add_dome_disc("BlushR", 721.0, 647.0, 86.0, 64.0, MATS["blush"], "Head",
                  rings=4, segs=40, dome=0.006, rim_back=0.0, head=True)

    # 5) 心形鼻 / 舌头 / W 嘴
    nx, nz = px2x(476.0), py2z(552.0)
    ny = head_surface_y(nx, nz) - 0.026
    add_heart("Nose", (nx, ny, nz), 0.049, 0.034, 0.044, MATS["nose"], "Head", head=True)
    # 高光点
    add_sphere("NoseGlow", (nx - 0.016, ny - 0.028, nz + 0.016), (0.009, 0.004, 0.006),
               "Head", MATS["pink_soft"], segs=16, rings=10, head=True)
    tx, tz = px2x(473.0), py2z(620.0)
    add_sphere("Tongue", (tx, head_surface_y(tx, tz) - 0.024, tz), (0.044, 0.020, 0.033),
               "Head", MATS["tongue"], head=True)
    mouth_pts = [(406, 575), (425, 592), (447, 603), (463, 592), (476, 584), (489, 592), (505, 604), (528, 594), (550, 580)]
    add_tube("Mouth", [surf_pt(px, py, 0.026) for px, py in mouth_pts],
             [0.9, 1.0, 0.9, 0.95, 1.0, 0.95, 0.9, 1.0, 0.9], 0.0145, "Head", MATS["line"], head=True)

    # 6) 胡须：图标左侧 3 根、右侧 2 根，深靛色
    whiskers = [
        [(188, 521), (150, 515), (112, 509), (86, 505)],
        [(174, 553), (140, 548), (108, 544), (84, 541)],
        [(168, 586), (138, 583), (108, 580), (86, 578)],
        [(758, 627), (805, 630), (862, 636), (930, 645)],
        [(780, 668), (832, 677), (886, 686), (936, 694)],
    ]
    for i, pts in enumerate(whiskers):
        root = surf_pt(pts[0][0], pts[0][1], 0.012)
        y0 = root[1]
        wpts = [root]
        for px, py in pts[1:]:
            wpts.append((px2x(px), y0 - 0.012 * (abs(px - pts[0][0]) / 120.0), py2z(py)))
        add_tube(f"Whisker{i}", wpts, [1.0, 0.95, 0.85, 0.45], 0.0105, "Head", MATS["whisker"], head=True)

    # 7) 耳朵（真实轮廓挤出的厚片 + 内耳贴图 + 马卡龙边沿光带）
    left_outer = [(294, 92), (316, 92), (352, 110), (412, 156), (470, 224), (452, 310),
                  (350, 338), (250, 318), (228, 252), (236, 186), (256, 130)]
    right_outer = [(850, 173), (884, 194), (904, 238), (900, 302), (884, 352), (820, 378),
                   (705, 342), (662, 282), (696, 226), (786, 194)]
    left_inner = [(280, 148), (336, 160), (388, 202), (406, 256), (390, 306), (334, 324),
                  (276, 302), (244, 252), (244, 198)]
    right_inner = [(682, 242), (744, 222), (812, 244), (864, 276), (870, 314), (844, 352),
                   (792, 366), (736, 356), (682, 328), (652, 292)]
    add_extruded_poly("EarOuterL", smooth_closed_poly(left_outer), -0.060, 0.16, MATS["fur_head"], "EarL", bevel=(0.024, 3), uv_mode="head")
    add_extruded_poly("EarOuterR", smooth_closed_poly(right_outer), -0.060, 0.16, MATS["fur_head"], "EarR", bevel=(0.024, 3), uv_mode="head")
    add_extruded_poly("EarInnerL", smooth_closed_poly(left_inner), -0.090, 0.022, MATS["inner_l"], "EarL", bevel=(0.010, 2), uv_mode="own")
    add_extruded_poly("EarInnerR", smooth_closed_poly(right_inner), -0.090, 0.022, MATS["inner_r"], "EarR", bevel=(0.010, 2), uv_mode="own")

    def rim(name, px_pts, mat, bone, y_const=-0.090, bevel=0.011, head=True, follow_head=False, offset=0.020):
        if follow_head:
            wpts = [surf_pt(px, dome_front_py(px), offset) for px in px_pts]
        else:
            wpts = [(px2x(px), y_const, py2z(py)) for px, py in px_pts]
        add_tube(name, wpts, [0.7, 1.0, 1.0, 0.7] if len(wpts) <= 4 else [0.6] + [1.0] * (len(wpts) - 2) + [0.6],
                 bevel, bone, mat, head=head)

    # 左耳外缘：桃粉 → 浅紫
    rim("EarRimL1", [(252, 290), (238, 236), (244, 176), (266, 126), (294, 95), (314, 93)], MATS["rim_peach"], "EarL", bevel=0.0095)
    rim("EarRimL2", [(314, 93), (354, 112), (412, 158), (464, 220)], MATS["rim_lilac"], "EarL", bevel=0.0095)
    # 右耳内缘粉→紫，外缘青蓝
    rim("EarRimR1", [(672, 268), (700, 226), (786, 196), (844, 176)], MATS["rim_pink"], "EarR", bevel=0.0095)
    rim("EarRimR2", [(848, 174), (886, 196), (904, 240), (900, 302), (882, 350)], MATS["rim_cyan"], "EarR", bevel=0.0095)
    # 头顶轮廓光带：桃 → 紫 → 青，沿图标圆顶线
    rim("HeadRimL", [244, 264, 282, 300, 322, 346, 368], MATS["rim_peach"], "Head", head=True, follow_head=True, offset=0.018, bevel=0.0095)
    rim("HeadRimM", [368, 390, 412, 436, 464, 492, 520, 550, 580, 606], MATS["rim_lilac"], "Head", head=True, follow_head=True, offset=0.018, bevel=0.0095)
    rim("HeadRimR", [606, 628, 648, 666, 684, 696], MATS["rim_cyan"], "Head", head=True, follow_head=True, offset=0.018, bevel=0.0095)
    # 左右脸颊侧缘光带（图标左粉右青）
    for band, mat, off, rng in [("CheekRimL", MATS["rim_peach"], 0.018, (430, 460, 490, 520, 548)), ("CheekRimR", MATS["rim_cyan"], 0.018, (430, 462, 495, 528, 560))]:
        pts = []
        for py in rng:
            w_px = interp_table(HEAD_PROFILE_PX, py)
            px = ICON_CX - w_px if band.endswith("L") else ICON_CX + w_px
            pts.append(surf_pt(px, py, off))
        add_tube(band, pts, [0.6, 1.0, 1.0, 1.0, 0.6], 0.009, "Head", mat, head=True)


# ---------------------------------------------------------------- body (Tom posture)
def torso_profile(z):
    # 圆润微胖家猫：梨形圆肚（最宽约 0.36m/侧、腹深约 0.30m），肩胸仍收窄保持与图标大头的比例
    table = [
        (0.45, 0.195, 0.165), (0.50, 0.300, 0.252), (0.57, 0.346, 0.292), (0.65, 0.364, 0.308),
        (0.73, 0.357, 0.303), (0.81, 0.330, 0.280), (0.89, 0.292, 0.242), (0.98, 0.258, 0.205),
        (1.04, 0.256, 0.194), (1.09, 0.226, 0.166), (1.125, 0.170, 0.131), (1.155, 0.085, 0.075),
    ]
    if z <= table[0][0]:
        return table[0][1], table[0][2]
    for i in range(len(table) - 1):
        z0, rx0, ry0 = table[i]; z1, rx1, ry1 = table[i + 1]
        if z <= z1:
            t = (z - z0) / (z1 - z0)
            t = t * t * (3 - 2 * t)
            return rx0 + (rx1 - rx0) * t, ry0 + (ry1 - ry0) * t
    return table[-1][1], table[-1][2]


def torso_center_y(z):
    # 腹部整体向前鼓出，背部只轻微后移，形成微胖家猫的小肚腩
    return -0.032 * max(0.0, 1.0 - ((z - 0.67) / 0.29) ** 2)


def torso_surface_y(x, z):
    rx, ry = torso_profile(z)
    cy = torso_center_y(z)
    q = max(0.0, 1.0 - (x / rx) ** 2)
    return cy - ry * math.sqrt(q)


def bind_weights_t(obj, t_list, weight_fn):
    groups = {}
    for v, t in zip(obj.data.vertices, t_list):
        ws = weight_fn(t, v.co)
        tot = sum(ws.values()) or 1.0
        for bn, w in ws.items():
            if w <= 1e-5:
                continue
            if bn not in groups:
                groups[bn] = obj.vertex_groups.new(name=bn)
            groups[bn].add([v.index], w / tot, 'REPLACE')
    mod = obj.modifiers.new("Armature", 'ARMATURE')
    mod.object = rig


def build_skinned_tube(name, ctrl, ctrl_radii, mat, n=30, M=18, weight_fn=None):
    """沿 Catmull-Rom 路径的平滑管状肢体/尾巴，可按路径参数平滑蒙皮。"""
    path = catmull_rom(ctrl, n)
    N = len(path)
    verts, uvs, tlist = [], [], []
    for i, p in enumerate(path):
        t = i / (N - 1)
        fi = t * (len(ctrl_radii) - 1)
        i0 = min(len(ctrl_radii) - 2, int(fi))
        r = ctrl_radii[i0] + (ctrl_radii[i0 + 1] - ctrl_radii[i0]) * (fi - i0)
        if i == 0:
            tan = (path[1] - path[0]).normalized()
        elif i == N - 1:
            tan = (path[-1] - path[-2]).normalized()
        else:
            tan = (path[i + 1] - path[i - 1]).normalized()
        ref = Vector((0, 1, 0)) if abs(tan.z) > 0.8 else Vector((0, 0, 1))
        nrm = tan.cross(ref)
        if nrm.length < 1e-5:
            nrm = Vector((1, 0, 0))
        nrm.normalize()
        binrm = tan.cross(nrm).normalized()
        for k in range(M):
            a = 2 * math.pi * k / M
            pos = p + r * (math.cos(a) * nrm + math.sin(a) * binrm)
            verts.append((pos.x, pos.y, pos.z))
            uvs.append((k / M, t))
            tlist.append(t)
    faces = []
    for i in range(N - 1):
        r0 = i * M; r1 = r0 + M
        for k in range(M):
            k2 = (k + 1) % M
            faces.append((r0 + k, r1 + k, r1 + k2, r0 + k2))
    c0 = len(verts); verts.append(tuple(path[0])); uvs.append((0.5, 0.0)); tlist.append(0.0)
    c1 = len(verts); verts.append(tuple(path[-1])); uvs.append((0.5, 1.0)); tlist.append(1.0)
    for k in range(M):
        faces.append((c0, k, (k + 1) % M))
        last = (N - 1) * M
        faces.append((c1, last + (k + 1) % M, last + k))
    obj = add_uv_mesh(name, verts, faces, uvs, "Root", mat, smooth=True, no_bind=True)
    if weight_fn is not None:
        bind_weights_t(obj, tlist, weight_fn)
    else:
        bind(obj, "Root")
    return obj


def build_torso():
    N, M = 30, 56
    zb, zt = 0.45, 1.155
    verts, uvs = [], []
    verts.append((0.0, 0.0, zb - 0.004)); uvs.append((0.5, 0.0))
    for i in range(1, N):
        u = i / N
        z = zb + (zt - zb) * u
        rx, ry = torso_profile(z)
        cy = torso_center_y(z)
        for k in range(M):
            phi = -math.pi + 2 * math.pi * k / M
            x = rx * math.sin(phi)
            y = cy - ry * math.cos(phi)
            verts.append((x, y, z))
            uvs.append((phi / (2 * math.pi) + 0.5, u))
    top_i = len(verts)
    verts.append((0.0, 0.0, zt + 0.006)); uvs.append((0.5, 1.0))
    faces = []
    for k in range(M):
        faces.append((0, 1 + k, 1 + (k + 1) % M))
    for i in range(N - 2):
        r0 = 1 + i * M; r1 = r0 + M
        for k in range(M):
            k2 = (k + 1) % M
            faces.append((r0 + k, r1 + k, r1 + k2, r0 + k2))
    last = 1 + (N - 2) * M
    for k in range(M):
        faces.append((last + k, top_i, last + (k + 1) % M))
    # 前面 phi=0 时 u=0.5 → fur_body.png 中心浅肚皮
    obj = add_uv_mesh("Torso", verts, faces, uvs, "Chest", MATS["fur_body"], smooth=True, no_bind=True)

    def wfn(co):
        z = co.z
        if z < 0.60:
            return {"Pelvis": 1.0}
        if z < 0.78:
            t = (z - 0.60) / 0.18
            return {"Pelvis": 1 - t, "Spine": t}
        if z < 0.98:
            t = (z - 0.78) / 0.20
            return {"Spine": 1 - t, "Chest": t}
        return {"Chest": 1.0}

    bind_weights(obj, wfn)


def build_limbs():
    for sgn, side in [(-1, "L"), (1, "R")]:
        # ---- 手臂：一条平滑蒙皮软管（埋入肩部→上臂→肘→前臂→腕）----
        # 微胖体型：肩膀随圆胸外移，手臂略缩短并加粗成肉感软管
        arm_ctrl = [
            (sgn * 0.15, 0.0, 1.000), (sgn * 0.265, 0.0, 0.985), (sgn * 0.345, 0.0, 0.885),
            (sgn * 0.405, 0.0, 0.775), (sgn * 0.445, -0.010, 0.665), (sgn * 0.475, -0.018, 0.555),
        ]
        arm_radii = [0.060, 0.100, 0.093, 0.085, 0.079, 0.069]

        def arm_w(t, co, side=side):
            if t < 0.34:
                return {f"UpperArm{side}": 1.0}
            if t < 0.52:
                k = (t - 0.34) / 0.18; k = k * k * (3 - 2 * k)
                return {f"UpperArm{side}": 1 - k, f"Forearm{side}": k}
            if t < 0.80:
                return {f"Forearm{side}": 1.0}
            if t < 0.94:
                k = (t - 0.80) / 0.14; k = k * k * (3 - 2 * k)
                return {f"Forearm{side}": 1 - k, f"Hand{side}": k}
            return {f"Hand{side}": 1.0}

        build_skinned_tube(f"Arm{side}", arm_ctrl, arm_radii, MATS["fur"], n=34, M=18, weight_fn=arm_w)

        P0 = (sgn * 0.500, -0.038, 0.465)
        add_sphere(f"Palm{side}", P0, (0.094, 0.075, 0.102), f"Hand{side}", MATS["fur"])
        for j, (ox, oy) in enumerate([(-0.058, -0.052), (0.0, -0.066), (0.058, -0.052)]):
            base = (P0[0] + ox, P0[1] + oy, P0[2] - 0.056)
            mid = (P0[0] + ox * 1.12, P0[1] + oy - 0.026, P0[2] - 0.112)
            tip = (P0[0] + ox * 1.18, P0[1] + oy - 0.032, P0[2] - 0.158)
            add_capsule(f"Finger{side}{j}A", base, mid, 0.037, 0.033, f"Hand{side}", MATS["fur"], segs=20, rings=10)
            add_capsule(f"Finger{side}{j}B", mid, tip, 0.033, 0.027, f"Hand{side}", MATS["fur"], segs=20, rings=10)
            add_sphere(f"FingerPad{side}{j}", (tip[0], tip[1] - 0.017, tip[2] - 0.008), (0.021, 0.011, 0.022),
                       f"Hand{side}", MATS["pink_soft"], segs=18, rings=10)
        tb = (P0[0] - sgn * 0.078, P0[1] - 0.046, P0[2] + 0.005)
        tm = (P0[0] - sgn * 0.122, P0[1] - 0.076, P0[2] - 0.032)
        tt = (P0[0] - sgn * 0.136, P0[1] - 0.088, P0[2] - 0.074)
        add_capsule(f"Thumb{side}A", tb, tm, 0.038, 0.034, f"Hand{side}", MATS["fur"], segs=20, rings=10)
        add_capsule(f"Thumb{side}B", tm, tt, 0.034, 0.028, f"Hand{side}", MATS["fur"], segs=20, rings=10)
        add_sphere(f"ThumbPad{side}", (tt[0], tt[1] - 0.016, tt[2] - 0.004), (0.021, 0.011, 0.022),
                   f"Hand{side}", MATS["pink_soft"], segs=18, rings=10)
        add_sphere(f"PalmPad{side}", (P0[0] - sgn * 0.010, P0[1] - 0.064, P0[2] - 0.022), (0.036, 0.011, 0.042),
                   f"Hand{side}", MATS["pink_soft"], segs=20, rings=12)

        # ---- 腿：一条平滑蒙皮软管（埋入髋部→大腿→膝→小腿→踝）----
        # 微胖体型：胯更宽、腿更短粗，脚掌也更厚实
        leg_ctrl = [
            (sgn * 0.105, 0.0, 0.620), (sgn * 0.165, 0.0, 0.560), (sgn * 0.185, 0.0, 0.440),
            (sgn * 0.192, -0.006, 0.335), (sgn * 0.192, 0.0, 0.220), (sgn * 0.192, 0.0, 0.100),
        ]
        leg_radii = [0.075, 0.135, 0.126, 0.112, 0.100, 0.085]

        def leg_w(t, co, side=side):
            if t < 0.34:
                return {f"Thigh{side}": 1.0}
            if t < 0.52:
                k = (t - 0.34) / 0.18; k = k * k * (3 - 2 * k)
                return {f"Thigh{side}": 1 - k, f"Shin{side}": k}
            if t < 0.80:
                return {f"Shin{side}": 1.0}
            if t < 0.94:
                k = (t - 0.80) / 0.14; k = k * k * (3 - 2 * k)
                return {f"Shin{side}": 1 - k, f"Foot{side}": k}
            return {f"Foot{side}": 1.0}

        build_skinned_tube(f"Leg{side}", leg_ctrl, leg_radii, MATS["fur"], n=30, M=18, weight_fn=leg_w)

        fx = sgn * 0.192
        add_sphere(f"Foot{side}", (fx, -0.094, 0.082), (0.150, 0.228, 0.082), f"Foot{side}", MATS["fur"], segs=36, rings=20)
        add_sphere(f"Heel{side}", (fx, 0.030, 0.095), (0.122, 0.118, 0.095), f"Foot{side}", MATS["fur"])
        for j, ox in enumerate([-0.082, 0.0, 0.082]):
            add_sphere(f"Toe{side}{j}", (fx + ox, -0.276 + abs(ox) * 0.15, 0.062),
                       (0.058, 0.076, 0.058), f"Foot{side}", MATS["fur"], segs=24, rings=14)
            add_sphere(f"ToePad{side}{j}", (fx + ox, -0.278 + abs(ox) * 0.15, 0.111),
                       (0.025, 0.032, 0.013), f"Foot{side}", MATS["pink_soft"], segs=18, rings=10)
        add_sphere(f"FootPad{side}", (fx, -0.162, 0.146), (0.052, 0.062, 0.015), f"Foot{side}", MATS["pink_soft"], segs=22, rings=12)


def catmull_rom(pts, n):
    pts = [Vector(p) for p in pts]
    P = [pts[0]] + pts + [pts[-1]]
    out = []
    for i in range(1, len(P) - 2):
        p0, p1, p2, p3 = P[i - 1], P[i], P[i + 1], P[i + 2]
        seg = n // (len(P) - 3)
        for j in range(seg):
            t = j / seg
            t2, t3 = t * t, t * t * t
            out.append(0.5 * ((2 * p1) + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2 + (-p0 + 3 * p1 - 3 * p2 + p3) * t3))
    out.append(pts[-1])
    return out


def build_tail():
    ctrl = [(0.04, 0.20, 0.53), (0.34, 0.35, 0.46), (0.62, 0.38, 0.60), (0.74, 0.28, 0.85), (0.66, 0.12, 1.02)]
    path = catmull_rom(ctrl, 30)
    N = len(path); M = 14
    verts, uvs = [], []
    radii = []
    for i, p in enumerate(path):
        t = i / (N - 1)
        r = 0.088 * (1 - t) ** 1.18 + 0.030
        if t > 0.94:
            r *= 0.85
        radii.append(r)
        if i == 0:
            tan = (path[1] - path[0]).normalized()
        elif i == N - 1:
            tan = (path[-1] - path[-2]).normalized()
        else:
            tan = (path[i + 1] - path[i - 1]).normalized()
        nrm = tan.cross(Vector((0, 0, 1)))
        if nrm.length < 1e-4:
            nrm = Vector((1, 0, 0))
        nrm.normalize()
        binrm = tan.cross(nrm).normalized()
        for k in range(M):
            a = 2 * math.pi * k / M
            pos = p + r * (math.cos(a) * nrm + math.sin(a) * binrm)
            verts.append((pos.x, pos.y, pos.z))
            uvs.append((k / M, t))
    faces = []
    for i in range(N - 1):
        r0 = i * M; r1 = r0 + M
        for k in range(M):
            k2 = (k + 1) % M
            faces.append((r0 + k, r1 + k, r1 + k2, r0 + k2))
    # caps
    c0 = len(verts); verts.append(tuple(path[0])); uvs.append((0.5, 0.0))
    c1 = len(verts); verts.append(tuple(path[-1])); uvs.append((0.5, 1.0))
    for k in range(M):
        faces.append((c0, k, (k + 1) % M))
        last = (N - 1) * M
        faces.append((c1, last + (k + 1) % M, last + k))
    obj = add_uv_mesh("Tail", verts, faces, uvs, "Tail1", MATS["fur"], smooth=True, no_bind=True)

    def wfn(co):
        # 按离三段骨链的投影参数分配权重
        v = Vector(co)
        best_t, best_d = 0.0, 1e9
        segs = [0, 1, 2]
        lens = [(path[i] - path[i - 1]).length for i in range(1, N)]
        total = sum(lens)
        acc = 0.0
        closest = 0.0
        best_i = 0
        for i, p in enumerate(path):
            d = (v - p).length_squared
            if d < best_d:
                best_d = d; best_i = i
        t = best_i / (N - 1)
        if t < 0.30:
            return {"Tail1": 1.0}
        if t < 0.42:
            k = (t - 0.30) / 0.12
            return {"Tail1": 1 - k, "Tail2": k}
        if t < 0.58:
            return {"Tail2": 1.0}
        if t < 0.72:
            k = (t - 0.58) / 0.14
            return {"Tail2": 1 - k, "Tail3": k}
        return {"Tail3": 1.0}

    bind_weights(obj, wfn)
    tip = path[-1]
    add_sphere("TailStar", (tip.x, tip.y - 0.005, tip.z + 0.015), (0.055, 0.055, 0.055), "Tail3", MATS["gold"], segs=28, rings=16)


def build_star():
    cz = 0.845
    cy = torso_surface_y(0.0, cz) - 0.020
    add_star("ChestStar", (0.0, cy, cz), 0.142, 0.036, 0.040, "Star", MATS["gold"], cross=False, aspect=(0.94, 1.18))
    add_star("ChestStarBack", (0.0, cy + 0.010, cz), 0.118, 0.029, 0.032, "Star", MATS["gold_bright"], cross=False, aspect=(0.94, 1.18))


def build_cat():
    build_torso()
    build_limbs()
    build_tail()
    build_star()


# ---------------------------------------------------------------- magic box prop
def build_box():
    bx = BOX_X
    # 盒体：开口方形盒（底板 + 四壁），带圆角
    add_cube("BoxBase", (bx, 0, 0.045), (0.52, 0.48, 0.075), "BoxRoot", MATS["box"], bevel=(0.03, 4))
    for name, loc, size in [
        ("BoxFront", (bx, -0.215, 0.16), (0.50, 0.055, 0.24)),
        ("BoxBack", (bx, 0.215, 0.16), (0.50, 0.055, 0.24)),
        ("BoxLeft", (bx - 0.225, 0, 0.16), (0.055, 0.44, 0.24)),
        ("BoxRight", (bx + 0.225, 0, 0.16), (0.055, 0.44, 0.24)),
    ]:
        add_cube(name, loc, size, "BoxRoot", MATS["box"], bevel=(0.022, 3))
    # 前面板：深色凹板 + 四角金饰 + 粉色描边
    add_cube("BoxPanel", (bx, -0.246, 0.155), (0.38, 0.028, 0.16), "BoxRoot", MATS["lid"], bevel=(0.045, 4))
    add_cube("BoxPanelInset", (bx, -0.262, 0.155), (0.30, 0.012, 0.10), "BoxRoot", MATS["box"], bevel=(0.03, 3))
    # 粉色圆角边框（四条细管）
    for name, loc, size in [
        ("BoxTrimT", (bx, -0.266, 0.238), (0.36, 0.018, 0.016)),
        ("BoxTrimB", (bx, -0.266, 0.072), (0.36, 0.018, 0.016)),
        ("BoxTrimL", (bx - 0.18, -0.266, 0.155), (0.016, 0.018, 0.182)),
        ("BoxTrimR", (bx + 0.18, -0.266, 0.155), (0.016, 0.018, 0.182)),
    ]:
        add_cube(name, loc, size, "BoxRoot", MATS["trim_pink"], bevel=(0.006, 2))
    # 四角金色小星
    for j, (dx, dz) in enumerate([(-0.205, 0.245), (0.205, 0.245), (-0.205, 0.065), (0.205, 0.065)]):
        add_star(f"BoxCornerStar{j}", (bx + dx, -0.262, dz), 0.036, 0.012, 0.016, "BoxRoot", MATS["gold"])
    # 正面中央金色菱形徽记
    add_sphere("BoxEmblem", (bx, -0.268, 0.155), (0.048, 0.012, 0.048), "BoxRoot", MATS["gold"], rot=(0, 45, 0), segs=4, rings=2)
    # 顶沿金边
    for name, loc, size in [
        ("BoxLipT", (bx, 0.215, 0.283), (0.54, 0.070, 0.026)),
        ("BoxLipB", (bx, -0.215, 0.283), (0.54, 0.070, 0.026)),
        ("BoxLipL", (bx - 0.245, 0, 0.283), (0.070, 0.46, 0.026)),
        ("BoxLipR", (bx + 0.245, 0, 0.283), (0.070, 0.46, 0.026)),
    ]:
        add_cube(name, loc, size, "BoxRoot", MATS["trim"], bevel=(0.012, 3))
    # 盒盖（铰链靠后 y=+0.16）
    add_cube("BoxLidMain", (bx, 0.205, 0.345), (0.55, 0.10, 0.075), "BoxLid", MATS["lid"], bevel=(0.026, 4), rot=(0, 0, 0))
    add_cube("BoxLidTop", (bx, 0.14, 0.395), (0.55, 0.28, 0.072), "BoxLid", MATS["lid"], bevel=(0.03, 4), rot=(12, 0, 0))
    add_cube("BoxLidInset", (bx, 0.135, 0.435), (0.40, 0.20, 0.024), "BoxLid", MATS["box"], bevel=(0.02, 3), rot=(12, 0, 0))
    add_star("BoxLidStar", (bx, 0.132, 0.455), 0.115, 0.038, 0.026, "BoxLid", MATS["gold"], rot=(12, 0, 0))
    # 盒内发光星芒（打开时升起）
    add_sphere("BoxGlowOrb", (bx, 0, 0.20), (0.07, 0.07, 0.05), "BoxStar", MATS["glow"], segs=20, rings=12)
    add_star("BoxStar", (bx, 0, 0.20), 0.17, 0.055, 0.04, "BoxStar", MATS["gold_bright"], rot=(0, 0, 0))


# ---------------------------------------------------------------- animation helpers
def rest_basis(bone_name, loc=(0, 0, 0), rot=(0, 0, 0), scale=(1, 1, 1)):
    b = rig.data.bones[bone_name]
    rest = b.matrix_local.copy()
    head = b.head_local.copy()
    D = (Matrix.Translation(head + Vector(loc)) @
         Euler([math.radians(a) for a in rot], 'XYZ').to_matrix().to_4x4() @
         Matrix.Diagonal(Vector((scale[0], scale[1], scale[2], 1.0))) @
         Matrix.Translation(-head))
    return rest.inverted() @ D @ rest


def set_pose(bone_name, loc=(0, 0, 0), rot=(0, 0, 0), scale=(1, 1, 1)):
    pb = rig.pose.bones[bone_name]
    pb.matrix_basis = rest_basis(bone_name, loc, rot, scale)


def key_bone(bone_name, frame, loc=(0, 0, 0), rot=(0, 0, 0), scale=(1, 1, 1)):
    set_pose(bone_name, loc, rot, scale)
    pb = rig.pose.bones[bone_name]
    pb.keyframe_insert(data_path="location", frame=frame, group=bone_name)
    pb.keyframe_insert(data_path="rotation_quaternion", frame=frame, group=bone_name)
    pb.keyframe_insert(data_path="scale", frame=frame, group=bone_name)


def key_all_rest(frame, exclude=()):
    for name in rig.pose.bones.keys():
        if name in exclude:
            continue
        if name == "BoxStar":
            key_bone(name, frame, scale=(0.001, 0.001, 0.001))
        else:
            key_bone(name, frame)


def new_action(name):
    if rig.animation_data is None:
        rig.animation_data_create()
    act = bpy.data.actions.new(name)
    act.use_fake_user = True
    rig.animation_data.action = act
    try:
        if hasattr(act, "slots") and len(act.slots) == 0:
            slot = act.slots.new(id_type='OBJECT', name=rig.name)
            rig.animation_data.action_slot = slot
    except Exception:
        pass
    return act


def finish_action(act, length, loop=False):
    act.frame_range
    rig.animation_data.action = None


def arm_pose(side, upper=(0, 0, 0), fore=(0, 0, 0), hand=(0, 0, 0)):
    key_bone(f"UpperArm{side}", 1)  # placeholder


def build_animations():
    # ---------------- Idle (2.4s loop)
    act = new_action("Idle")
    L = int(2.4 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    for f, z, s in [(1, 0, (1, 1, 1)), (int(0.6 * FPS), 0.020, (1.02, 1.02, 0.985)), (int(1.2 * FPS), 0, (1, 1, 1)),
                    (int(1.8 * FPS), 0.016, (1.015, 1.015, 0.99)), (L + 1, 0, (1, 1, 1))]:
        key_bone("Chest", f, loc=(0, 0, z), scale=s)
        key_bone("Spine", f, loc=(0, 0, z * 0.4), scale=(1 + (s[0] - 1) * 0.5, 1, 1))
    for f, rot in [(1, (0, 0, 0)), (int(0.5 * FPS), (-1.8, 0, 2.4)), (int(1.1 * FPS), (1.2, 0, -1.8)),
                   (int(1.7 * FPS), (-1.0, 0, 1.4)), (L + 1, (0, 0, 0))]:
        key_bone("Head", f, rot=rot)
    for f, a in [(1, 0), (int(0.7 * FPS), 0), (int(0.82 * FPS), 7), (int(0.94 * FPS), -3), (int(1.06 * FPS), 0),
                 (int(1.8 * FPS), 0), (int(1.88 * FPS), -5), (int(1.98 * FPS), 2), (int(2.08 * FPS), 0), (L + 1, 0)]:
        key_bone("EarL", f, rot=(0, a, 0))
        key_bone("EarR", f, rot=(0, -a * 0.7, 0))
    for f, rz in [(1, 0), (int(0.6 * FPS), 9), (int(1.2 * FPS), 0), (int(1.8 * FPS), -9), (L + 1, 0)]:
        key_bone("Tail1", f, rot=(0, 0, rz))
        key_bone("Tail2", f, rot=(0, 0, rz * 0.8))
        key_bone("Tail3", f, rot=(0, 0, rz * 0.6))
    for f, s in [(1, 1.0), (int(0.8 * FPS), 1.08), (int(1.6 * FPS), 0.98), (L + 1, 1.0)]:
        key_bone("Star", f, scale=(s, s, s))
    for f, a in [(1, 0), (int(0.8 * FPS), 4), (int(1.6 * FPS), -3), (L + 1, 0)]:
        key_bone("UpperArmL", f, rot=(0, a * 0.5, 0)); key_bone("UpperArmR", f, rot=(0, -a * 0.5, 0))
        key_bone("ForearmL", f, rot=(a * 0.8, 0, 0)); key_bone("ForearmR", f, rot=(-a * 0.8, 0, 0))
    finish_action(act, L, True)

    # ---------------- HeadPat (1.4s)
    act = new_action("HeadPat")
    L = int(1.4 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    keys = [
        (1, 0, (1, 1, 1), (0, 0, 0), 0),
        (int(0.25 * FPS), 0.06, (1.02, 1.03, 0.96), (0, -6, 7), 14),
        (int(0.55 * FPS), 0.03, (1.015, 1.02, 0.975), (0, 4, -5), -10),
        (int(0.9 * FPS), 0.01, (1.005, 1.01, 0.99), (0, -2, 3), 5),
        (L + 1, 0, (1, 1, 1), (0, 0, 0), 0),
    ]
    for f, z, cs, hrot, ear in keys:
        key_bone("Chest", f, loc=(0, 0, z), scale=cs)
        key_bone("Head", f, rot=hrot)
        key_bone("EarL", f, rot=(0, ear, -ear * 0.3))
        key_bone("EarR", f, rot=(0, -ear, ear * 0.3))
    for f, s in [(1, 1), (int(0.4 * FPS), 1.18), (int(0.9 * FPS), 1.05), (L + 1, 1)]:
        key_bone("Star", f, scale=(s, s, s))
    for f, rz in [(1, 0), (int(0.35 * FPS), 20), (int(0.8 * FPS), -14), (L + 1, 0)]:
        key_bone("Tail1", f, rot=(0, 0, rz)); key_bone("Tail2", f, rot=(0, 0, rz * 0.8)); key_bone("Tail3", f, rot=(0, 0, rz * 0.5))
    for f, a in [(1, 0), (int(0.4 * FPS), -10), (int(0.9 * FPS), 5), (L + 1, 0)]:
        key_bone("UpperArmL", f, rot=(0, a * 0.5, 0)); key_bone("UpperArmR", f, rot=(0, -a * 0.5, 0))
        key_bone("ForearmL", f, rot=(a, 0, 0)); key_bone("ForearmR", f, rot=(-a, 0, 0))
    finish_action(act, L)

    # ---------------- BellyPoke (1.4s)
    act = new_action("BellyPoke")
    L = int(1.4 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    for f, s, y, z in [(1, (1, 1, 1), 0, 0), (int(0.18 * FPS), (1.07, 0.94, 0.90), 0.06, -0.02),
                       (int(0.45 * FPS), (0.96, 1.06, 1.05), -0.03, 0.025), (int(0.75 * FPS), (1.02, 0.985, 0.98), 0.0, -0.008),
                       (L + 1, (1, 1, 1), 0, 0)]:
        key_bone("Spine", f, loc=(0, -y * 0.4, z * 0.5), scale=s)
        key_bone("Pelvis", f, loc=(0, 0, z * 0.2), scale=(1, 1, 1))
    for f, sc in [(1, 1), (int(0.22 * FPS), 1.65), (int(0.55 * FPS), 1.28), (int(0.9 * FPS), 1.08), (L + 1, 1)]:
        key_bone("Star", f, scale=(sc, sc, sc), rot=(0, 25 if sc > 1.2 else 0, 0))
    for f, rot in [(1, (0, 0, 0)), (int(0.25 * FPS), (-10, 0, 0)), (int(0.65 * FPS), (5, 0, 0)), (L + 1, (0, 0, 0))]:
        key_bone("Head", f, rot=rot)
    for f, a in [(1, 0), (int(0.25 * FPS), -35), (int(0.65 * FPS), 8), (L + 1, 0)]:
        key_bone("UpperArmL", f, rot=(0, -a * 0.8, -12 if a else 0)); key_bone("UpperArmR", f, rot=(0, a * 0.8, 12 if a else 0))
        key_bone("ForearmL", f, rot=(0, -abs(a) * 0.35, 0)); key_bone("ForearmR", f, rot=(0, abs(a) * 0.35, 0))
    for f, rz in [(1, 0), (int(0.3 * FPS), 26), (int(0.75 * FPS), -14), (L + 1, 0)]:
        key_bone("Tail1", f, rot=(0, 0, rz)); key_bone("Tail2", f, rot=(0, 0, rz * 0.9)); key_bone("Tail3", f, rot=(0, 0, rz * 0.7))
    for f, a in [(1, 0), (int(0.25 * FPS), 12), (int(0.6 * FPS), -6), (L + 1, 0)]:
        key_bone("EarL", f, rot=(0, a, -a * 0.5)); key_bone("EarR", f, rot=(0, -a, a * 0.5))
    finish_action(act, L)

    # ---------------- Wave (1.8s)
    act = new_action("Wave")
    L = int(1.8 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    # 右臂（画面右侧）举起：UpperArm 绕 Y 负角抬起，前臂再抬，手掌左右摆
    arm_keys = [(1, 0, 0, 0), (int(0.25 * FPS), -98, -28, 0), (int(0.52 * FPS), -104, -34, 20),
                (int(0.76 * FPS), -104, -26, -20), (int(1.0 * FPS), -104, -34, 20),
                (int(1.24 * FPS), -104, -28, -14), (int(1.48 * FPS), -50, -10, 0), (L + 1, 0, 0, 0)]
    for f, up, fore, hand in arm_keys:
        key_bone("UpperArmR", f, rot=(0, up, 6 if up else 0))
        key_bone("ForearmR", f, rot=(0, fore, 0))
        key_bone("HandR", f, rot=(0, 0, hand))
    for f, rot in [(1, (0, 0, 0)), (int(0.4 * FPS), (-2, 0, -7)), (int(0.9 * FPS), (-1, 0, 6)), (int(1.4 * FPS), (0, 0, -4)), (L + 1, (0, 0, 0))]:
        key_bone("Head", f, rot=rot)
    for f, z in [(1, 0), (int(0.35 * FPS), 0.025), (int(1.1 * FPS), 0.018), (int(1.5 * FPS), 0), (L + 1, 0)]:
        key_bone("Chest", f, loc=(0, 0, z))
    for f, a in [(1, 0), (int(0.4 * FPS), -6), (int(0.9 * FPS), 6), (int(1.3 * FPS), -4), (L + 1, 0)]:
        key_bone("UpperArmL", f, rot=(0, -a * 0.5, 0)); key_bone("ForearmL", f, rot=(0, 0, a * 0.5))
    for f, rz in [(1, 0), (int(0.4 * FPS), 16), (int(1.0 * FPS), -14), (L + 1, 0)]:
        key_bone("Tail1", f, rot=(0, 0, rz)); key_bone("Tail2", f, rot=(0, 0, rz * 0.8)); key_bone("Tail3", f, rot=(0, 0, rz * 0.5))
    for f, s in [(1, 1), (int(0.5 * FPS), 1.12), (int(1.1 * FPS), 1.05), (L + 1, 1)]:
        key_bone("Star", f, scale=(s, s, s))
    for f, a in [(1, 0), (int(0.4 * FPS), -5), (int(1.0 * FPS), 4), (L + 1, 0)]:
        key_bone("EarL", f, rot=(0, a, 0)); key_bone("EarR", f, rot=(0, -a, 0))
    finish_action(act, L)

    # ---------------- BoxOpen (1.9s)
    act = new_action("BoxOpen")
    L = int(1.9 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    for f, ang in [(1, 0), (int(0.25 * FPS), -112), (int(0.45 * FPS), -98), (int(1.35 * FPS), -104), (int(1.65 * FPS), 0), (L + 1, 0)]:
        key_bone("BoxLid", f, rot=(ang, 0, 0))
    for f, z, s, rz in [(1, 0, 0.001, 0), (int(0.22 * FPS), 0.62, 1.15, 0), (int(0.55 * FPS), 0.72, 1.30, 130),
                        (int(0.95 * FPS), 0.55, 1.12, 260), (int(1.25 * FPS), 0.05, 1.0, 350), (int(1.35 * FPS), 0, 0.001, 360), (L + 1, 0, 0.001, 360)]:
        key_bone("BoxStar", f, loc=(0, 0, z), scale=(s, s, s), rot=(0, 0, rz))
    for f, rot in [(1, (0, 0, 0)), (int(0.4 * FPS), (-3, 0, 20)), (int(1.0 * FPS), (2, 0, 16)), (int(1.5 * FPS), (0, 0, 0)), (L + 1, (0, 0, 0))]:
        key_bone("Head", f, rot=rot)
    for f, a in [(1, 0), (int(0.35 * FPS), 8), (int(0.9 * FPS), 4), (L + 1, 0)]:
        key_bone("EarR", f, rot=(0, -a, 0))
    for f, rz in [(1, 0), (int(0.5 * FPS), -12), (int(1.1 * FPS), 10), (L + 1, 0)]:
        key_bone("Tail1", f, rot=(0, 0, rz)); key_bone("Tail2", f, rot=(0, 0, rz * 0.8)); key_bone("Tail3", f, rot=(0, 0, rz * 0.5))
    for f, s in [(1, 1), (int(0.6 * FPS), 1.15), (int(1.3 * FPS), 1.05), (L + 1, 1)]:
        key_bone("Star", f, scale=(s, s, s))
    # 右手伸向盒子再回来
    for f, up in [(1, 0), (int(0.35 * FPS), -55), (int(0.95 * FPS), -72), (int(1.4 * FPS), -20), (L + 1, 0)]:
        key_bone("UpperArmR", f, rot=(0, up, 18 if up else 0))
        key_bone("ForearmR", f, rot=(0, up * 0.4, 0))
    finish_action(act, L)

    # ---------------- Splash (2.6s)
    act = new_action("Splash")
    L = int(2.6 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    bxoff = -BOX_X
    box_keys = [
        (1, (bxoff, 0, 0.95), (1.20, 1.20, 1.20)),
        (int(0.18 * FPS), (bxoff, 0, 0), (1.18, 1.18, 1.10)),
        (int(0.30 * FPS), (bxoff, 0, 0.10), (1.16, 1.16, 1.14)),
        (int(0.44 * FPS), (bxoff, 0, 0), (1.15, 1.15, 1.15)),
        (int(1.25 * FPS), (bxoff, 0, 0), (1.12, 1.12, 1.12)),
        (int(1.62 * FPS), (-0.28, 0, 0.10), (1.02, 1.02, 1.02)),
        (int(1.82 * FPS), (0, 0, 0), (1.0, 1.0, 1.0)),
        (L + 1, (0, 0, 0), (1.0, 1.0, 1.0)),
    ]
    for f, loc, sc in box_keys:
        key_bone("BoxRoot", f, loc=loc, scale=sc)
    for f, ang in [(1, 0), (int(0.16 * FPS), 4), (int(0.22 * FPS), -3), (int(0.42 * FPS), -116), (int(0.56 * FPS), -100),
                   (int(1.52 * FPS), -102), (int(1.82 * FPS), 0), (L + 1, 0)]:
        key_bone("BoxLid", f, rot=(ang, 0, 0))
    for f, z, sc, rz in [(1, 0, 0.001, 0), (int(0.30 * FPS), 0, 0.001, 0), (int(0.52 * FPS), 0.72, 1.30, 60),
                         (int(0.85 * FPS), 0.86, 1.48, 160), (int(1.25 * FPS), 0.72, 1.26, 260),
                         (int(1.55 * FPS), 0.24, 1.02, 340), (int(1.70 * FPS), 0, 0.001, 360), (L + 1, 0, 0.001, 360)]:
        key_bone("BoxStar", f, loc=(0, 0, z), scale=(sc, sc, sc), rot=(0, 0, rz))
    cat_keys = [
        (1, (0, 0, -0.30), 0.001),
        (int(0.52 * FPS), (0, 0, -0.22), 0.22),
        (int(0.82 * FPS), (0, -0.12, 0.46), 1.06),
        (int(1.08 * FPS), (0, 0, 0), 1.0),
        (int(1.18 * FPS), (0, 0, 0.055), 1.015),
        (int(1.32 * FPS), (0, 0, 0), 1.0),
        (L + 1, (0, 0, 0), 1.0),
    ]
    for f, loc, sc in cat_keys:
        key_bone("CatRoot", f, loc=loc, scale=(sc, sc, sc))
    for f, arm, headrot in [(1, 0, (0, 0, 0)), (int(0.62 * FPS), -55, (-8, 0, 0)), (int(0.85 * FPS), -112, (-4, 0, 0)),
                            (int(1.08 * FPS), -30, (5, 0, 0)), (int(1.3 * FPS), 0, (0, 0, 0)), (L + 1, 0, (0, 0, 0))]:
        key_bone("UpperArmL", f, rot=(0, -arm * 0.75, -10 if arm else 0)); key_bone("ForearmL", f, rot=(0, arm * 0.3, 0))
        key_bone("UpperArmR", f, rot=(0, arm * 0.75, 10 if arm else 0)); key_bone("ForearmR", f, rot=(0, -arm * 0.3, 0))
        key_bone("Head", f, rot=headrot)
    for f, a in [(1, 0), (int(0.62 * FPS), 8), (int(0.9 * FPS), -5), (L + 1, 0)]:
        key_bone("EarL", f, rot=(0, a, 0)); key_bone("EarR", f, rot=(0, -a, 0))
    for f, rz in [(1, 0), (int(0.62 * FPS), 18), (int(0.95 * FPS), -16), (int(1.4 * FPS), 8), (L + 1, 0)]:
        key_bone("Tail1", f, rot=(0, 0, rz)); key_bone("Tail2", f, rot=(0, 0, rz * 0.9)); key_bone("Tail3", f, rot=(0, 0, rz * 0.6))
    for f, s in [(1, 1), (int(0.5 * FPS), 1.1), (int(0.95 * FPS), 1.35), (int(1.4 * FPS), 1.05), (L + 1, 1)]:
        key_bone("Star", f, scale=(s, s, s))
    wave_keys = [(1, 0, 0, 0), (int(1.45 * FPS), 0, 0, 0), (int(1.58 * FPS), -100, -30, 0), (int(1.72 * FPS), -104, -32, 20),
                 (int(1.86 * FPS), -104, -26, -18), (int(2.0 * FPS), -104, -32, 16), (int(2.16 * FPS), -104, -26, -10),
                 (int(2.28 * FPS), -40, -8, 0), (L + 1, 0, 0, 0)]
    for f, up, fore, hand in wave_keys:
        key_bone("UpperArmR", f, rot=(0, up, 6 if up else 0)); key_bone("ForearmR", f, rot=(0, fore, 0)); key_bone("HandR", f, rot=(0, 0, hand))
    for f, tilt in [(1, 0), (int(1.45 * FPS), 0), (int(1.7 * FPS), -5), (int(2.1 * FPS), 4), (L + 1, 0)]:
        key_bone("Head", f, rot=(0, 0, tilt))
    finish_action(act, L)


# ---------------------------------------------------------------- export
def export_glb():
    bpy.ops.object.select_all(action='DESELECT')
    bpy.context.view_layer.objects.active = rig
    rig.select_set(True)
    for o in bpy.data.objects:
        if o.type == 'MESH':
            o.select_set(True)
    bpy.ops.export_scene.gltf(
        filepath=str(OUT_GLB), export_format='GLB', use_selection=True, export_yup=True,
        export_apply=False, export_animations=True, export_animation_mode='ACTIONS',
        export_anim_single_armature=True, export_anim_slide_to_zero=True,
        export_optimize_animation_size=True, export_optimize_animation_keep_anim_armature=True,
        export_force_sampling=True, export_bake_animation=False, export_image_format='AUTO',
        export_materials='EXPORT', export_texcoords=True, export_normals=True, export_tangents=False,
        export_cameras=False, export_lights=False, export_extras=False, export_skins=True,
    )
    print("GLB exported:", OUT_GLB, OUT_GLB.stat().st_size)


# ---------------------------------------------------------------- render
def setup_render():
    scene.render.engine = 'CYCLES'
    scene.cycles.device = 'CPU'
    scene.cycles.samples = 18 if FAST else 40
    scene.cycles.use_denoising = True
    scene.render.resolution_x = 600 if FAST else 720
    scene.render.resolution_y = 600 if FAST else 720
    scene.render.film_transparent = False
    scene.view_settings.view_transform = 'AgX'
    scene.view_settings.look = 'AgX - Medium High Contrast'
    scene.view_settings.exposure = -0.46
    world = bpy.data.worlds.new("PreviewWorld")
    world.use_nodes = True
    bg = world.node_tree.nodes["Background"]
    bg.inputs[0].default_value = (0.030, 0.028, 0.075, 1)
    bg.inputs[1].default_value = 0.28
    scene.world = world

    def area(name, loc, energy, color, size=3.0, target=(0, 0, 1.15)):
        ld = bpy.data.lights.new(name, 'AREA')
        ld.energy = energy
        ld.color = color
        ld.size = size
        ob = bpy.data.objects.new(name, ld)
        bpy.context.collection.objects.link(ob)
        ob.location = loc
        direction = Vector(target) - Vector(loc)
        ob.rotation_euler = direction.to_track_quat('-Z', 'Y').to_euler()
        return ob

    area("Key", (-2.6, -3.6, 3.8), 185, (0.95, 0.93, 1.0), 3.5, target=(0, 0, 1.35))
    area("Fill", (2.4, -3.2, 1.6), 64, (0.82, 0.85, 1.0), 4.0, target=(0, 0, 1.0))
    area("PinkRim", (-3.0, 1.4, 2.8), 250, (1.0, 0.35, 0.62), 2.5, target=(0, 0, 1.45))
    area("BlueRim", (3.0, 1.2, 2.8), 280, (0.30, 0.62, 1.0), 2.5, target=(0.1, 0, 1.45))
    area("Under", (0.6, -2.0, 0.15), 45, (1.0, 0.72, 0.6), 2.0, target=(0, 0, 0.2))

    cam_data = bpy.data.cameras.new("PreviewCam")
    cam_data.lens = 70
    cam = bpy.data.objects.new("PreviewCam", cam_data)
    bpy.context.collection.objects.link(cam)
    scene.camera = cam
    return cam


def point_camera(cam, loc, target):
    cam.location = loc
    direction = Vector(target) - Vector(loc)
    cam.rotation_euler = direction.to_track_quat('-Z', 'Y').to_euler()


def render_preview(cam, name, loc=(0.16, -5.1, 1.42), target=(0.16, 0, 1.08), frame=None, action=None):
    scene.render.film_transparent = False
    scene.render.image_settings.color_mode = 'RGB'
    if action:
        rig.animation_data.action = bpy.data.actions.get(action)
    elif rig.animation_data:
        rig.animation_data.action = None
    if frame is not None:
        scene.frame_set(frame)
    point_camera(cam, loc, target)
    scene.render.filepath = str(HERE / name)
    bpy.ops.render.render(write_still=True)
    print("rendered", scene.render.filepath)


def render_head_ortho(cam):
    """隐藏非头部，正交透明底渲染，用于和图标 1:1 叠加验证。"""
    if rig.animation_data:
        rig.animation_data.action = None
    for pb in rig.pose.bones:
        pb.matrix_basis = Matrix.Identity(4)
    scene.frame_set(1)
    hidden = []
    for o in bpy.data.objects:
        if o.type == 'MESH' and o not in HEAD_OBJS:
            hidden.append((o, o.hide_render))
            o.hide_render = True
    old_film = scene.render.film_transparent
    old_mode = scene.render.image_settings.color_mode
    old_rx, old_ry = scene.render.resolution_x, scene.render.resolution_y
    old_cam = cam.data.type
    scene.render.film_transparent = True
    scene.render.image_settings.color_mode = 'RGBA'
    scene.render.resolution_x = scene.render.resolution_y = 1024
    cam.data.type = 'ORTHO'
    cam.data.ortho_scale = 1.64
    cam.location = (0, -6.0, 1.48)
    cam.rotation_euler = (math.radians(90), 0, 0)
    scene.render.filepath = str(HERE / "_head_ortho.png")
    bpy.ops.render.render(write_still=True)
    print("rendered head ortho")
    for o, h in hidden:
        o.hide_render = h
    scene.render.film_transparent = old_film
    scene.render.image_settings.color_mode = old_mode
    scene.render.resolution_x, scene.render.resolution_y = old_rx, old_ry
    cam.data.type = old_cam


def main():
    make_rig()
    MATS.update(make_materials())
    build_cat()
    build_head()
    build_box()
    build_animations()
    export_glb()
    bpy.ops.wm.save_as_mainfile(filepath=str(OUT_BLEND))
    cam = setup_render()
    if rig.animation_data:
        rig.animation_data.action = None
    for pb in rig.pose.bones:
        pb.matrix_basis = Matrix.Identity(4)
    render_head_ortho(cam)
    if FAST:
        render_preview(cam, "preview_front.png", (0.12, -5.1, 1.40), (0.14, 0, 1.08))
        render_preview(cam, "preview_three_quarter.png", (2.7, -4.4, 1.72), (0.14, 0, 1.08))
        return
    render_preview(cam, "preview_front.png", (0.12, -5.1, 1.40), (0.14, 0, 1.08))
    render_preview(cam, "preview_three_quarter.png", (2.7, -4.4, 1.72), (0.14, 0, 1.08))
    render_preview(cam, "preview_side.png", (4.8, -1.8, 1.45), (0.12, 0, 1.10))
    render_preview(cam, "preview_wave.png", (0.35, -5.2, 1.45), (0.10, 0, 1.10), frame=18, action="Wave")
    render_preview(cam, "preview_boxopen.png", (1.5, -4.9, 1.65), (0.24, 0, 1.10), frame=18, action="BoxOpen")
    render_preview(cam, "preview_splash.png", (0.25, -5.2, 1.50), (0.0, 0, 1.12), frame=int(0.9 * FPS), action="Splash")
    render_preview(cam, "preview_headpat.png", (0.2, -5.0, 1.5), (0.08, 0, 1.12), frame=8, action="HeadPat")
    render_preview(cam, "preview_bellypoke.png", (0.2, -5.0, 1.42), (0.08, 0, 1.05), frame=7, action="BellyPoke")
    render_preview(cam, "preview_idle.png", (0.2, -5.0, 1.45), (0.10, 0, 1.10), frame=18, action="Idle")


if __name__ == "__main__":
    main()
