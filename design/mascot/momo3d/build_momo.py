#!/usr/bin/env python3
"""用 Blender 4.5 程序化构建完整站立猫身「墨墨」+ 魔盒道具，绑定骨骼、生成动画并导出 GLB。"""
import bpy, bmesh, math, os, sys, random
from mathutils import Vector, Matrix, Euler
from pathlib import Path

HERE = Path(__file__).resolve().parent
TEX = HERE / "textures"
OUT_GLB = HERE / "momo.glb"
OUT_BLEND = HERE / "momo.blend"
FPS = 30

# ---------------------------------------------------------------- cleanup
bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.render.fps = FPS
scene.unit_settings.system = 'METRIC'

rig = None


def new_mat(name, color=(1,1,1,1), rough=0.5, metal=0.0, emission=None, emit_strength=0.0,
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
        "fur": new_mat("MomoFur", texture="fur.png", rough=0.58, sheen=0.18),
        "eye": new_mat("MomoEye", texture="eye.png", rough=0.34, coat=0.0, emission=(1,1,1), emit_strength=0.30),
        "inner_ear": new_mat("MomoInnerEar", color=(1.0, 0.38, 0.64, 1), rough=0.52, sheen=0.22, emission=(1.0, 0.25, 0.55), emit_strength=0.08),
        "blush": new_mat("MomoBlush", texture="blush.png", rough=0.9, alpha=True, emission=(1,1,1), emit_strength=0.05),
        "pink": new_mat("MomoPink", color=(1.0, 0.42, 0.60, 1), rough=0.32, coat=0.25),
        "whisker": new_mat("MomoWhisker", color=(0.78, 0.74, 0.95, 1), rough=0.45),
        "line": new_mat("MomoLine", color=(0.055, 0.045, 0.12, 1), rough=0.55),
        "gold": new_mat("MomoGold", color=(1.0, 0.72, 0.24, 1), rough=0.20, metal=0.55,
                        emission=(1.0, 0.58, 0.16), emit_strength=2.2, coat=0.25),
        "box": new_mat("MomoBox", color=(0.055, 0.052, 0.14, 1), rough=0.36, metal=0.15, coat=0.25),
        "lid": new_mat("MomoLid", color=(0.085, 0.080, 0.22, 1), rough=0.30, metal=0.15, coat=0.3),
        "trim": new_mat("MomoTrim", color=(0.26, 0.23, 0.62, 1), rough=0.24, metal=0.55, coat=0.2),
        "glow": new_mat("MomoGlow", color=(1.0, 0.55, 0.12, 1), rough=0.5,
                        emission=(1.0, 0.48, 0.10), emit_strength=4.5),
    }


MATS = {}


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


def finish(obj, bone, mat, smooth=True, bevel=None, subsurf=None):
    if bevel:
        mod = obj.modifiers.new("Bevel", 'BEVEL')
        mod.width = bevel[0]
        mod.segments = bevel[1]
        mod.limit_method = 'ANGLE'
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
    bind(obj, bone)
    return obj


def bind(obj, bone):
    vg = obj.vertex_groups.new(name=bone)
    vg.add(list(range(len(obj.data.vertices))), 1.0, 'REPLACE')
    mod = obj.modifiers.new("Armature", 'ARMATURE')
    mod.object = rig


def add_sphere(name, loc, radii, bone, mat, rot=(0,0,0), segs=32, rings=18, subsurf=None):
    bpy.ops.mesh.primitive_uv_sphere_add(segments=segs, ring_count=rings, radius=1.0, location=loc)
    obj = bpy.context.object
    obj.name = name
    obj.scale = radii
    obj.rotation_euler = [math.radians(a) for a in rot]
    apply_transforms(obj)
    return finish(obj, bone, mat, bevel=None, subsurf=subsurf)


def add_cube(name, loc, size, bone, mat, rot=(0,0,0), bevel=(0.06,4), segs=32):
    bpy.ops.mesh.primitive_cube_add(size=1.0, location=loc)
    obj = bpy.context.object
    obj.name = name
    obj.scale = size
    obj.rotation_euler = [math.radians(a) for a in rot]
    apply_transforms(obj)
    return finish(obj, bone, mat, bevel=bevel)


def add_cone(name, loc, rad, depth, bone, mat, rot=(0,0,0), verts=3, scale=(1,1,1)):
    bpy.ops.mesh.primitive_cone_add(vertices=verts, radius1=rad, radius2=0.0, depth=depth, location=loc)
    obj = bpy.context.object
    obj.name = name
    obj.scale = scale
    obj.rotation_euler = [math.radians(a) for a in rot]
    apply_transforms(obj)
    return obj


def add_tube(name, points, radii, bevel, bone, mat, res_u=16, bevel_res=6):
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
    obj = bpy.data.objects.new(name, cu)
    bpy.context.collection.objects.link(obj)
    select_only(obj)
    bpy.ops.object.convert(target='MESH')
    obj = bpy.context.object
    apply_transforms(obj)
    return finish(obj, bone, mat)


def add_eye(name, loc, rx, rz, yaw_deg, bone, mat):
    """微凸椭圆眼球，UV 0..1 贴整张眼睛贴图。"""
    segs, rings = 40, 8
    verts, faces, uvs = [], [], []
    # 中心点
    verts.append((0.0, -0.018, 0.0)); uvs.append((0.5, 0.5))
    for ri in range(1, rings + 1):
        r = ri / rings
        for si in range(segs):
            a = 2 * math.pi * si / segs
            x = rx * r * math.cos(a)
            z = rz * r * math.sin(a)
            y = -0.018 * (1 - r * r)
            verts.append((x, y, z))
            uvs.append((0.5 + 0.5 * r * math.cos(a), 0.5 + 0.5 * r * math.sin(a)))
    # faces
    for si in range(segs):
        faces.append((0, 1 + si, 1 + (si + 1) % segs))
    for ri in range(1, rings):
        base0 = 1 + (ri - 1) * segs
        base1 = 1 + ri * segs
        for si in range(segs):
            a = base0 + si; b = base0 + (si + 1) % segs
            c = base1 + (si + 1) % segs; d = base1 + si
            faces.append((a, d, c, b))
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
    obj.location = loc
    obj.rotation_euler = (0, 0, math.radians(yaw_deg))
    select_only(obj)
    bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
    # 法线朝 -Y（front）
    select_only(obj)
    bpy.ops.object.mode_set(mode='EDIT')
    bpy.ops.mesh.select_all(action='SELECT')
    bpy.ops.mesh.normals_make_consistent(inside=False)
    bpy.ops.object.mode_set(mode='OBJECT')
    return finish(obj, bone, mat)


def add_plane_oval(name, loc, rx, rz, yaw_deg, bone, mat, dome=0.004):
    segs = 36
    verts = [(0.0, -dome, 0.0)]
    uvs = [(0.5, 0.5)]
    for si in range(segs):
        a = 2 * math.pi * si / segs
        verts.append((rx * math.cos(a), 0.0, rz * math.sin(a)))
        uvs.append((0.5 + 0.5 * math.cos(a), 0.5 + 0.5 * math.sin(a)))
    faces = [(0, 1 + si, 1 + (si + 1) % segs) for si in range(segs)]
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(verts, [], faces)
    mesh.update()
    uv_layer = mesh.uv_layers.new(name="UVMap")
    for poly in mesh.polygons:
        for li in poly.loop_indices:
            uv_layer.data[li].uv = uvs[mesh.loops[li].vertex_index]
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    obj.location = loc
    obj.rotation_euler = (0, 0, math.radians(yaw_deg))
    select_only(obj)
    bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
    select_only(obj)
    bpy.ops.object.mode_set(mode='EDIT')
    bpy.ops.mesh.select_all(action='SELECT')
    bpy.ops.mesh.normals_make_consistent(inside=False)
    bpy.ops.object.mode_set(mode='OBJECT')
    return finish(obj, bone, mat)


def add_star(name, center, outer, inner, thickness, bone, mat, cross=False, rot=(0,0,0)):
    def one_star(axis):
        pts2 = []
        for i in range(8):
            a = math.pi / 2 + i * math.pi / 4  # 顶角朝上
            r = outer if i % 2 == 0 else inner
            pts2.append((math.cos(a) * r, math.sin(a) * r))
        n = len(pts2)
        verts = []
        for y in (-thickness/2, thickness/2):
            for (px, pz) in pts2:
                if axis == 'xz':
                    verts.append((px, y, pz))
                else:  # yz 平面（朝右），法线沿 X
                    verts.append((y, px, pz))
        faces = []
        # front/back fan
        for side in range(2):
            base = side * n
            for i in range(1, n - 1):
                faces.append((base, base + i, base + i + 1))
        # sides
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
        select_only(obj)
        bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
        select_only(obj)
        bpy.ops.object.mode_set(mode='EDIT')
        bpy.ops.mesh.select_all(action='SELECT')
        bpy.ops.mesh.normals_make_consistent(inside=False)
        bpy.ops.object.mode_set(mode='OBJECT')
        finish(obj, bone, mat, bevel=(min(thickness*0.25, 0.012), 2), smooth=False)
        return obj
    if cross:
        # 合并两个相交的星形：暂时把两个对象都绑定，各自独立动画也可
        one_star('xz')
        one_star('yz')
    else:
        one_star('xz')


def add_heart(name, center, scale, thickness, bone, mat):
    n = 40
    pts = []
    for i in range(n):
        t = 2 * math.pi * i / n
        x = 16 * math.sin(t) ** 3 / 17.0 * scale
        z = (13 * math.cos(t) - 5 * math.cos(2*t) - 2 * math.cos(3*t) - math.cos(4*t)) / 17.0 * scale
        pts.append((x, z + 0.08 * scale))
    verts = []
    for y in (-thickness/2, thickness/2):
        for (px, pz) in pts:
            verts.append((center[0] + px, center[1] + y, center[2] + pz))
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
    select_only(obj)
    bpy.ops.object.mode_set(mode='EDIT')
    bpy.ops.mesh.select_all(action='SELECT')
    bpy.ops.mesh.normals_make_consistent(inside=False)
    bpy.ops.object.mode_set(mode='OBJECT')
    finish(obj, bone, mat, bevel=(0.008, 2), smooth=True)


# ---------------------------------------------------------------- rig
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
        return b

    bone("Root", (0,0,0), (0,0,0.25))
    bone("CatRoot", (0,0,0), (0,0,0.25), "Root")
    bone("Body", (0,0,0.55), (0,0,0.95), "CatRoot")
    bone("Head", (0,0,1.12), (0,0,1.65), "Body")
    bone("EarL", (-0.36,0,1.98), (-0.48,0,2.42), "Head")
    bone("EarR", (0.36,0,1.98), (0.48,0,2.42), "Head")
    bone("ArmL", (-0.41,-0.02,0.96), (-0.50,-0.04,0.66), "Body")
    bone("HandL", (-0.50,-0.04,0.67), (-0.55,-0.07,0.52), "ArmL")
    bone("ArmR", (0.41,-0.02,0.96), (0.50,-0.04,0.66), "Body")
    bone("HandR", (0.50,-0.04,0.67), (0.55,-0.07,0.52), "ArmR")
    bone("Tail", (0.10,0.25,0.60), (0.55,0.35,1.00), "Body")
    bone("Star", (0,-0.34,0.88), (0,-0.42,0.88), "Body")
    bone("BoxRoot", (0.82,0.02,0.0), (0.82,0.02,0.30), "Root")
    bone("BoxLid", (0.82,0.29,0.45), (0.82,0.29,0.65), "BoxRoot")
    bone("BoxStar", (0.82,0.02,0.22), (0.82,0.02,0.40), "BoxRoot")
    bpy.ops.object.mode_set(mode='OBJECT')
    for pb in rig.pose.bones:
        pb.rotation_mode = 'QUATERNION'


# ---------------------------------------------------------------- character
def build_cat():
    fur = MATS["fur"]
    # body & hip
    add_sphere("Body", (0, 0.0, 0.78), (0.42, 0.33, 0.46), "Body", fur)
    # legs / feet
    for sx, tag in ((-1, "L"), (1, "R")):
        add_sphere(f"Leg{tag}", (sx*0.21, 0.02, 0.29), (0.155, 0.16, 0.26), "Body", fur)
        add_sphere(f"Foot{tag}", (sx*0.225, -0.135, 0.12), (0.185, 0.25, 0.12), "Body", fur)
        # 小肉垫（正面）
        add_sphere(f"Toe{tag}1", (sx*0.28, -0.36, 0.10), (0.035, 0.022, 0.035), "Body", MATS["pink"], segs=16, rings=10)
        add_sphere(f"Toe{tag}2", (sx*0.225, -0.375, 0.10), (0.035, 0.022, 0.038), "Body", MATS["pink"], segs=16, rings=10)
        add_sphere(f"Toe{tag}3", (sx*0.17, -0.36, 0.10), (0.035, 0.022, 0.035), "Body", MATS["pink"], segs=16, rings=10)

    # head
    add_sphere("HeadMesh", (0, -0.02, 1.60), (0.66, 0.56, 0.52), "Head", fur, segs=40, rings=24)
    # cheeks slightly fuller
    add_sphere("CheekL", (-0.33, -0.25, 1.44), (0.29, 0.23, 0.25), "Head", fur, segs=24, rings=14)
    add_sphere("CheekR", (0.33, -0.25, 1.44), (0.29, 0.23, 0.25), "Head", fur, segs=24, rings=14)

    # ears: outer dark triangular rounded cone + inner pink-violet
    for sx, tag in ((-1, "L"), (1, "R")):
        rot_y = -18 if sx < 0 else 18
        ear = add_cone(f"Ear{tag}", (sx*0.36, 0.02, 2.22), 0.33, 0.66, "Head", fur,
                       rot=(0, rot_y, 0), verts=3, scale=(1.0, 0.55, 1.0))
        # 用倒角与细分把三角锥边角磨圆
        finish(ear, "Head", fur, bevel=(0.085, 4), subsurf=1)
        inner = add_cone(f"EarInner{tag}", (sx*0.365, -0.105, 2.185), 0.175, 0.38, "Head", MATS["inner_ear"],
                         rot=(0, rot_y, 0), verts=3, scale=(1.0, 0.22, 1.0))
        finish(inner, "Head", MATS["inner_ear"], bevel=(0.05, 3), subsurf=1)

    # eyes
    add_eye("EyeL", (-0.27, -0.552, 1.64), 0.195, 0.215, -6, "Head", MATS["eye"])
    add_eye("EyeR", (0.27, -0.552, 1.64), 0.195, 0.215, 6, "Head", MATS["eye"])

    # brows
    add_tube("BrowL", [(-0.40, -0.49, 1.92), (-0.31, -0.52, 1.955), (-0.21, -0.50, 1.93)], [0.35,1,0.35], 0.014, "Head", MATS["line"])
    add_tube("BrowR", [(0.40, -0.49, 1.92), (0.31, -0.52, 1.955), (0.21, -0.50, 1.93)], [0.35,1,0.35], 0.014, "Head", MATS["line"])

    # nose (heart)
    add_heart("Nose", (0, -0.588, 1.49), 0.052, 0.035, "Head", MATS["pink"])
    # mouth W + tongue
    add_tube("MouthL", [(0, -0.582, 1.43), (-0.035, -0.585, 1.405), (-0.075, -0.575, 1.42), (-0.115, -0.555, 1.44)],
             [0.9,1,1,0.4], 0.009, "Head", MATS["line"])
    add_tube("MouthR", [(0, -0.582, 1.43), (0.035, -0.585, 1.405), (0.075, -0.575, 1.42), (0.115, -0.555, 1.44)],
             [0.9,1,1,0.4], 0.009, "Head", MATS["line"])
    add_sphere("Tongue", (0, -0.575, 1.395), (0.042, 0.022, 0.050), "Head", MATS["pink"], segs=20, rings=12)

    # blush
    add_plane_oval("BlushL", (-0.455, -0.43, 1.47), 0.085, 0.052, -35, "Head", MATS["blush"])
    add_plane_oval("BlushR", (0.455, -0.43, 1.47), 0.085, 0.052, 35, "Head", MATS["blush"])

    # whiskers (3 each side)
    for sx, tag in ((-1, "L"), (1, "R")):
        zs = [1.58, 1.52, 1.46]
        for i, z in enumerate(zs):
            x0 = sx * 0.40
            x1 = sx * (0.68 + 0.02 * i)
            x2 = sx * (0.86 + 0.02 * i)
            y0 = -0.44 + 0.015 * i
            add_tube(f"Whisker{tag}{i}", [(x0, y0, z), (x1, y0 - 0.02, z + (0.055 if i == 0 else -0.035)), (x2, y0 + 0.01, z + (0.09 if i == 0 else -0.08))],
                     [0.7, 0.85, 0.25], 0.006, "Head", MATS["whisker"], res_u=10, bevel_res=4)

    # arms: upper arm on Arm bone, paw on Hand bone
    for sx, tag in ((-1, "L"), (1, "R")):
        add_sphere(f"Arm{tag}", (sx*0.455, -0.05, 0.845), (0.118, 0.128, 0.215), f"Arm{tag}", fur, rot=(0, sx*14, 0))
        add_sphere(f"Paw{tag}", (sx*0.505, -0.08, 0.635), (0.132, 0.140, 0.132), f"Hand{tag}", fur, segs=24, rings=14)
        add_sphere(f"PalmPad{tag}", (sx*0.525, -0.205, 0.625), (0.058, 0.020, 0.062), f"Hand{tag}", MATS["pink"], segs=16, rings=10)

    # tail: curved tube behind body, tip curls up
    add_tube("Tail",
             [(0.10, 0.27, 0.60), (0.42, 0.42, 0.62), (0.68, 0.36, 0.88), (0.64, 0.22, 1.15), (0.47, 0.18, 1.24)],
             [0.85, 0.88, 0.78, 0.62, 0.38], 0.082, "Tail", fur, res_u=16, bevel_res=10)
    add_sphere("TailTip", (0.45, 0.18, 1.25), (0.058, 0.058, 0.058), "Tail", MATS["gold"], segs=16, rings=10)

    # chest four-point star
    add_star("ChestStar", (0, -0.365, 0.88), 0.155, 0.048, 0.045, "Star", MATS["gold"])


def build_box(cx=0.82):
    box = MATS["box"]
    # body
    add_cube("BoxBody", (cx, 0.02, 0.21), (0.55, 0.50, 0.42), "BoxRoot", box, bevel=(0.075, 5))
    # rim trim near top
    add_cube("BoxTrim", (cx, 0.02, 0.422), (0.585, 0.535, 0.042), "BoxRoot", MATS["trim"], bevel=(0.035, 4))
    # inner glow slab
    add_cube("BoxGlow", (cx, 0.02, 0.43), (0.46, 0.41, 0.012), "BoxRoot", MATS["glow"], bevel=(0.01, 2))
    # lid (weighted to lid bone)
    add_cube("BoxLidMesh", (cx, 0.02, 0.505), (0.60, 0.55, 0.095), "BoxLid", MATS["lid"], bevel=(0.045, 4))
    # front emblem star
    add_star("BoxFrontStar", (cx, -0.252, 0.235), 0.095, 0.030, 0.028, "BoxRoot", MATS["gold"])
    # magic star inside box (rises during BoxOpen / Splash), crossed 3D star
    add_star("BoxMagicStar", (cx, 0.02, 0.22), 0.115, 0.036, 0.045, "BoxStar", MATS["gold"], cross=True)


# ---------------------------------------------------------------- animation helpers
def rest_basis(bone_name, loc=(0,0,0), rot=(0,0,0), scale=(1,1,1)):
    """世界轴向的位移/旋转/缩放（围绕骨骼头部）→ pose bone matrix_basis。"""
    b = rig.data.bones[bone_name]
    rest = b.matrix_local.copy()
    head = b.head_local.copy()
    # 围绕骨骼头部做旋转/缩放，再叠加世界轴位移
    D = (Matrix.Translation(head + Vector(loc)) @
         Euler([math.radians(a) for a in rot], 'XYZ').to_matrix().to_4x4() @
         Matrix.Diagonal(Vector((scale[0], scale[1], scale[2], 1.0))) @
         Matrix.Translation(-head))
    return rest.inverted() @ D @ rest


def set_pose(bone_name, loc=(0,0,0), rot=(0,0,0), scale=(1,1,1)):
    pb = rig.pose.bones[bone_name]
    pb.matrix_basis = rest_basis(bone_name, loc, rot, scale)


def key_bone(bone_name, frame, loc=(0,0,0), rot=(0,0,0), scale=(1,1,1)):
    set_pose(bone_name, loc, rot, scale)
    pb = rig.pose.bones[bone_name]
    pb.keyframe_insert(data_path="location", frame=frame, group=bone_name)
    pb.keyframe_insert(data_path="rotation_quaternion", frame=frame, group=bone_name)
    pb.keyframe_insert(data_path="scale", frame=frame, group=bone_name)


def key_all_rest(frame, exclude=()):
    for name in rig.pose.bones.keys():
        if name in exclude:
            continue
        key_bone(name, frame)


def new_action(name):
    if rig.animation_data is None:
        rig.animation_data_create()
    act = bpy.data.actions.new(name)
    act.use_fake_user = True
    rig.animation_data.action = act
    # Blender 4.4+ 确保 action slot 绑定到 rig
    try:
        if hasattr(act, "slots") and len(act.slots) == 0:
            slot = act.slots.new(id_type='OBJECT', name=rig.name)
            rig.animation_data.action_slot = slot
    except Exception:
        pass
    return act


def finish_action(act, length_frames, loop=False):
    act.frame_range  # touch
    # 线性/贝塞尔默认都可用；保持平滑插值
    for fc in act.fcurves if hasattr(act, 'fcurves') else []:
        for kp in fc.keyframe_points:
            kp.interpolation = 'BEZIER'
    rig.animation_data.action = None


def build_animations():
    # ---------------- Idle (2.4s loop)
    act = new_action("Idle")
    L = int(2.4 * FPS)
    key_all_rest(1)
    key_all_rest(L + 1)
    # 呼吸起伏
    for f, z, s in [(1, 0, (1,1,1)), (int(0.6*FPS), 0.022, (1.01,1.01,0.995)), (int(1.2*FPS), 0, (1,1,1)),
                    (int(1.8*FPS), 0.018, (1.008,1.008,0.996)), (L+1, 0, (1,1,1))]:
        key_bone("Body", f, loc=(0,0,z), scale=s)
    # 头部轻微摆动
    for f, rot in [(1,(0,0,0)), (int(0.5*FPS), (-1.5,0,2.0)), (int(1.1*FPS), (1.0,0,-1.5)),
                   (int(1.7*FPS), (-1.0,0,1.2)), (L+1,(0,0,0))]:
        key_bone("Head", f, rot=rot)
    # 耳朵偶尔轻抖
    for f, a in [(1,0), (int(0.7*FPS), 0), (int(0.8*FPS), 5), (int(0.9*FPS), -2), (int(1.0*FPS), 0),
                 (int(1.75*FPS), 0), (int(1.83*FPS), -4), (int(1.92*FPS), 1.5), (int(2.0*FPS), 0), (L+1,0)]:
        key_bone("EarL", f, rot=(0, a, 0))
        key_bone("EarR", f, rot=(0, -a*0.8, 0))
    # 尾巴缓慢摆动
    for f, rz in [(1,0), (int(0.6*FPS), 8), (int(1.2*FPS), 0), (int(1.8*FPS), -8), (L+1,0)]:
        key_bone("Tail", f, rot=(0, 0, rz))
    # 星徽轻微脉动
    for f, s in [(1,1.0), (int(0.8*FPS), 1.08), (int(1.6*FPS), 0.98), (L+1,1.0)]:
        key_bone("Star", f, scale=(s,s,s))
    # 手臂轻摆
    for f, a in [(1,0), (int(0.8*FPS), 3.5), (int(1.6*FPS), -2.5), (L+1,0)]:
        key_bone("ArmL", f, rot=(0, a, 0))
        key_bone("ArmR", f, rot=(0, -a, 0))
    finish_action(act, L, True)

    # ---------------- HeadPat (1.4s)
    act = new_action("HeadPat")
    L = int(1.4 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    keys = [
        (1, (0,0,0), (1,1,1), (0,0,0), (0,0,0)),
        (int(0.25*FPS), (0.1, -3, 6), (1.03,1.03,0.97), (0, -14, 4), (0, 10, -3)),
        (int(0.55*FPS), (0.06, 2, -5), (1.02,1.02,0.98), (0, 8, -2), (0, -8, 2)),
        (int(0.9*FPS), (0.02, 0, 3), (1.01,1.01,0.99), (0, -4, 1), (0, 4, -1)),
        (L+1, (0,0,0), (1,1,1), (0,0,0), (0,0,0)),
    ]
    for f, bodyloc, bodys, headrot, earrot in keys:
        key_bone("Body", f, loc=bodyloc, scale=bodys)
        key_bone("Head", f, rot=headrot)
        key_bone("EarL", f, rot=earrot)
        key_bone("EarR", f, rot=(earrot[0], -earrot[1], -earrot[2]))
    for f, s in [(1,1), (int(0.4*FPS), 1.18), (int(0.9*FPS), 1.05), (L+1,1)]:
        key_bone("Star", f, scale=(s,s,s))
    for f, rz in [(1,0), (int(0.35*FPS), 16), (int(0.8*FPS), -10), (L+1,0)]:
        key_bone("Tail", f, rot=(0,0,rz))
    for f, a in [(1,0), (int(0.4*FPS), -12), (int(0.9*FPS), 6), (L+1,0)]:
        key_bone("ArmL", f, rot=(0,a,0)); key_bone("ArmR", f, rot=(0,-a,0))
    finish_action(act, L)

    # ---------------- BellyPoke (1.4s)
    act = new_action("BellyPoke")
    L = int(1.4 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    for f, s, z in [(1,(1,1,1),0), (int(0.18*FPS),(1.06,1.05,0.92),-0.035), (int(0.45*FPS),(0.97,0.97,1.05),0.03),
                    (int(0.75*FPS),(1.02,1.02,0.98),-0.01), (L+1,(1,1,1),0)]:
        key_bone("Body", f, loc=(0,0,z), scale=s)
    for f, sc, rz in [(1,1,0), (int(0.22*FPS),1.65,25), (int(0.55*FPS),1.28,-10), (int(0.9*FPS),1.08,0), (L+1,1,0)]:
        key_bone("Star", f, scale=(sc,sc,sc), rot=(0,rz,0))
    for f, rot in [(1,(0,0,0)), (int(0.25*FPS),(9,0,0)), (int(0.65*FPS),(-4,0,0)), (L+1,(0,0,0))]:
        key_bone("Head", f, rot=rot)
    for f, a in [(1,0), (int(0.25*FPS),-28), (int(0.65*FPS),8), (L+1,0)]:
        key_bone("ArmL", f, rot=(0,a,0)); key_bone("ArmR", f, rot=(0,-a,0))
    for f, rz in [(1,0), (int(0.3*FPS), 22), (int(0.75*FPS), -12), (L+1,0)]:
        key_bone("Tail", f, rot=(0,0,rz))
    for f, a in [(1,0),(int(0.25*FPS),10),(int(0.6*FPS),-5),(L+1,0)]:
        key_bone("EarL", f, rot=(0,a,0)); key_bone("EarR", f, rot=(0,-a,0))
    finish_action(act, L)

    # ---------------- Wave (1.8s)
    act = new_action("Wave")
    L = int(1.8 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    arm_keys = [(1,0,0), (int(0.25*FPS),-108,0), (int(0.55*FPS),-108,22), (int(0.8*FPS),-108,-18),
                (int(1.05*FPS),-108,22), (int(1.3*FPS),-108,-12), (int(1.5*FPS),-55,0), (L+1,0,0)]
    for f, arm, hand in arm_keys:
        key_bone("ArmR", f, rot=(0, arm, 8 if arm else 0))
        key_bone("HandR", f, rot=(0, hand, 0))
    for f, rot in [(1,(0,0,0)), (int(0.4*FPS),(-2,0,-8)), (int(0.9*FPS),(-1,0,6)), (int(1.4*FPS),(0,0,-4)), (L+1,(0,0,0))]:
        key_bone("Head", f, rot=rot)
    for f, z in [(1,0), (int(0.35*FPS),0.03), (int(1.1*FPS),0.02), (int(1.5*FPS),0), (L+1,0)]:
        key_bone("Body", f, loc=(0,0,z))
    for f, rz in [(1,0), (int(0.4*FPS),14), (int(1.0*FPS),-12), (L+1,0)]:
        key_bone("Tail", f, rot=(0,0,rz))
    for f, s in [(1,1),(int(0.5*FPS),1.12),(int(1.1*FPS),1.05),(L+1,1)]:
        key_bone("Star", f, scale=(s,s,s))
    for f, a in [(1,0),(int(0.4*FPS),-4),(int(1.0*FPS),3),(L+1,0)]:
        key_bone("EarL", f, rot=(0,a,0)); key_bone("EarR", f, rot=(0,-a,0))
    finish_action(act, L)

    # ---------------- BoxOpen (1.9s)
    act = new_action("BoxOpen")
    L = int(1.9 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    # 盒盖打开：绕 X 负角度
    for f, ang in [(1,0), (int(0.25*FPS),-112), (int(0.45*FPS),-98), (int(1.35*FPS),-104), (int(1.65*FPS),0), (L+1,0)]:
        key_bone("BoxLid", f, rot=(ang, 0, 0))
    # 星芒从盒内升起再落回
    for f, z, s, rz in [(1,0,0.001,0), (int(0.22*FPS),0.60,1.15,0), (int(0.55*FPS),0.68,1.30,130),
                        (int(0.95*FPS),0.52,1.12,260), (int(1.25*FPS),0.05,1.0,350), (int(1.35*FPS),0,0.001,360), (L+1,0,0.001,360)]:
        key_bone("BoxStar", f, loc=(0,0,z), scale=(s,s,s), rot=(0,0,rz))
    # 墨墨看向盒子
    for f, rot in [(1,(0,0,0)), (int(0.4*FPS),(-3,0,22)), (int(1.0*FPS),(2,0,18)), (int(1.5*FPS),(0,0,0)), (L+1,(0,0,0))]:
        key_bone("Head", f, rot=rot)
    for f, a in [(1,0),(int(0.35*FPS),8),(int(0.9*FPS),4),(L+1,0)]:
        key_bone("EarR", f, rot=(0,-a,0))
    for f, rz in [(1,0), (int(0.5*FPS), -10), (int(1.1*FPS), 10), (L+1,0)]:
        key_bone("Tail", f, rot=(0,0,rz))
    for f, s in [(1,1),(int(0.6*FPS),1.15),(int(1.3*FPS),1.05),(L+1,1)]:
        key_bone("Star", f, scale=(s,s,s))
    finish_action(act, L)

    # ---------------- Splash (2.6s)
    act = new_action("Splash")
    L = int(2.6 * FPS)
    key_all_rest(1); key_all_rest(L + 1)
    # 起始：墨墨隐藏，魔盒在画面中央
    # BoxRoot rest 位置 x=.82；用 loc x=-0.82 让盒子到中心
    box_keys = [
        (1, (-0.82, 0, 0.95), (1.20,1.20,1.20), (0,0,0)),
        (int(0.18*FPS), (-0.82, 0, 0), (1.18,1.18,1.10), (0,0,0)),
        (int(0.30*FPS), (-0.82, 0, 0.10), (1.16,1.16,1.14), (0,0,0)),
        (int(0.44*FPS), (-0.82, 0, 0), (1.15,1.15,1.15), (0,0,0)),
        (int(1.25*FPS), (-0.82, 0, 0), (1.12,1.12,1.12), (0,0,0)),
        (int(1.62*FPS), (-0.28, 0, 0.10), (1.02,1.02,1.02), (0,0,0)),
        (int(1.82*FPS), (0, 0, 0), (1.0,1.0,1.0), (0,0,0)),
        (L+1, (0, 0, 0), (1.0,1.0,1.0), (0,0,0)),
    ]
    for f, loc, sc, rot in box_keys:
        key_bone("BoxRoot", f, loc=loc, scale=sc, rot=rot)
    # 盒盖：开场轻颤，随后打开，最后合上
    for f, ang in [(1,0), (int(0.16*FPS),4), (int(0.22*FPS),-3), (int(0.42*FPS),-116), (int(0.56*FPS),-100),
                   (int(1.52*FPS),-102), (int(1.82*FPS),0), (L+1,0)]:
        key_bone("BoxLid", f, rot=(ang,0,0))
    # 盒内星芒：开盖后升起，随后落回盒内
    star_keys = [(1,0,0.001,0), (int(0.30*FPS),0,0.001,0), (int(0.52*FPS),0.72,1.30,60),
                 (int(0.85*FPS),0.86,1.48,160), (int(1.25*FPS),0.72,1.26,260),
                 (int(1.55*FPS),0.24,1.02,340), (int(1.70*FPS),0,0.001,360), (L+1,0,0.001,360)]
    for f, z, sc, rz in star_keys:
        key_bone("BoxStar", f, loc=(0,0,z), scale=(sc,sc,sc), rot=(0,0,rz))
    # 墨墨：从盒中小小身影弹出，跳到地面，落地回弹
    cat_keys = [
        (1, (0,0,-0.30), 0.001),
        (int(0.52*FPS), (0,0,-0.22), 0.22),
        (int(0.82*FPS), (0,-0.12,0.46), 1.06),
        (int(1.08*FPS), (0,0,0), 1.0),
        (int(1.18*FPS), (0,0,0.055), 1.015),
        (int(1.32*FPS), (0,0,0), 1.0),
        (L+1, (0,0,0), 1.0),
    ]
    for f, loc, sc in cat_keys:
        key_bone("CatRoot", f, loc=loc, scale=(sc,sc,sc))
    # 跳跃姿态：手臂上举→落下，尾巴甩动
    for f, arm, headrot in [(1,(0,0), (0,0,0)), (int(0.62*FPS), (-55,0), (-8,0,0)), (int(0.85*FPS), (-112,0), (-4,0,0)),
                            (int(1.08*FPS), (-30,0), (5,0,0)), (int(1.3*FPS), (0,0), (0,0,0)), (L+1,(0,0), (0,0,0))]:
        key_bone("ArmL", f, rot=(0, arm[0]*0.7, 0))
        key_bone("ArmR", f, rot=(0, -arm[0]*0.7, 0))
        key_bone("Head", f, rot=headrot)
    for f, a in [(1,0), (int(0.62*FPS), 8), (int(0.9*FPS), -5), (L+1,0)]:
        key_bone("EarL", f, rot=(0,a,0)); key_bone("EarR", f, rot=(0,-a,0))
    for f, rz in [(1,0), (int(0.62*FPS), 18), (int(0.95*FPS), -16), (int(1.4*FPS), 8), (L+1,0)]:
        key_bone("Tail", f, rot=(0,0,rz))
    for f, s in [(1,1),(int(0.5*FPS),1.1),(int(0.95*FPS),1.35),(int(1.4*FPS),1.05),(L+1,1)]:
        key_bone("Star", f, scale=(s,s,s))
    # 落定后挥手致意
    wave_keys = [(1,0,0), (int(1.45*FPS),0,0), (int(1.58*FPS),-105,0), (int(1.72*FPS),-105,22),
                 (int(1.86*FPS),-105,-18), (int(2.0*FPS),-105,18), (int(2.16*FPS),-105,-10), (int(2.28*FPS),-40,0), (L+1,0,0)]
    for f, arm, hand in wave_keys:
        key_bone("ArmR", f, rot=(0, arm, 8 if arm else 0))
        key_bone("HandR", f, rot=(0, hand, 0))
    for f, tilt in [(1,0),(int(1.45*FPS),0),(int(1.7*FPS),-5),(int(2.1*FPS),4),(L+1,0)]:
        key_bone("Head", f, rot=(0,0,tilt))
    finish_action(act, L)


# ---------------------------------------------------------------- export
def export_glb():
    select_only(rig)
    bpy.ops.object.select_all(action='SELECT')
    bpy.ops.export_scene.gltf(
        filepath=str(OUT_GLB),
        export_format='GLB',
        use_selection=True,
        export_yup=True,
        export_apply=False,
        export_animations=True,
        export_animation_mode='ACTIONS',
        export_anim_single_armature=True,
        export_anim_slide_to_zero=True,
        export_optimize_animation_size=True,
        export_optimize_animation_keep_anim_armature=True,
        export_force_sampling=True,
        export_bake_animation=False,
        export_image_format='AUTO',
        export_materials='EXPORT',
        export_texcoords=True,
        export_normals=True,
        export_tangents=False,
        export_cameras=False,
        export_lights=False,
        export_extras=False,
        export_skins=True,
    )
    print("GLB exported:", OUT_GLB, OUT_GLB.stat().st_size)


# ---------------------------------------------------------------- preview render
def setup_render():
    scene.render.engine = 'CYCLES'
    scene.cycles.device = 'CPU'
    scene.cycles.samples = 40
    scene.cycles.use_denoising = True
    scene.render.resolution_x = 720
    scene.render.resolution_y = 720
    scene.render.film_transparent = False
    scene.view_settings.view_transform = 'AgX'
    scene.view_settings.look = 'AgX - Medium High Contrast'
    world = bpy.data.worlds.new("PreviewWorld")
    world.use_nodes = True
    bg = world.node_tree.nodes["Background"]
    bg.inputs[0].default_value = (0.035, 0.032, 0.075, 1)
    bg.inputs[1].default_value = 0.35
    scene.world = world

    def area(name, loc, energy, color, size=3.0):
        ld = bpy.data.lights.new(name, 'AREA')
        ld.energy = energy
        ld.color = color
        ld.size = size
        ob = bpy.data.objects.new(name, ld)
        bpy.context.collection.objects.link(ob)
        ob.location = loc
        direction = Vector((0, 0, 1.1)) - Vector(loc)
        ob.rotation_euler = direction.to_track_quat('-Z', 'Y').to_euler()
        return ob

    area("Key", (-2.4, -3.2, 3.6), 170, (0.92, 0.90, 1.0), 3.5)
    area("PinkRim", (-3.0, 1.2, 2.2), 240, (1.0, 0.30, 0.58), 2.5)
    area("BlueRim", (3.0, 0.8, 2.4), 280, (0.24, 0.58, 1.0), 2.5)
    area("Fill", (0.8, -3.0, 1.0), 60, (0.85, 0.82, 1.0), 4.0)

    cam_data = bpy.data.cameras.new("PreviewCam")
    cam_data.lens = 70
    cam = bpy.data.objects.new("PreviewCam", cam_data)
    bpy.context.collection.objects.link(cam)
    scene.camera = cam
    return cam


def point_camera(cam, loc, target=(0, 0, 1.25)):
    cam.location = loc
    direction = Vector(target) - Vector(loc)
    cam.rotation_euler = direction.to_track_quat('-Z', 'Y').to_euler()


def render_preview(cam, name, loc=(0.3, -5.2, 1.55), target=(0.04, 0, 1.20), frame=None, action=None):
    if action:
        rig.animation_data.action = bpy.data.actions.get(action)
    if frame is not None:
        scene.frame_set(frame)
    point_camera(cam, loc, target)
    scene.render.filepath = str(HERE / name)
    bpy.ops.render.render(write_still=True)
    print("rendered", scene.render.filepath)


def main():
    global MATS
    make_rig()
    MATS = make_materials()
    build_cat()
    build_box()
    build_animations()
    export_glb()
    # 保存 .blend
    bpy.ops.wm.save_as_mainfile(filepath=str(OUT_BLEND))
    # 渲染预览
    cam = setup_render()
    rig.animation_data.action = None
    for pb in rig.pose.bones:
        pb.matrix_basis = Matrix.Identity(4)
    render_preview(cam, "preview_front.png", (0.0, -5.4, 1.45), (0.06, 0, 1.18))
    render_preview(cam, "preview_three_quarter.png", (2.6, -4.7, 1.75), (0.08, 0, 1.18))
    render_preview(cam, "preview_side.png", (4.4, -2.2, 1.5), (0.08, 0, 1.18))
    render_preview(cam, "preview_wave.png", (0.6, -5.2, 1.5), (0.04, 0, 1.18), frame=24, action="Wave")
    render_preview(cam, "preview_boxopen.png", (1.6, -5.0, 1.65), (0.22, 0, 1.18), frame=18, action="BoxOpen")
    render_preview(cam, "preview_splash.png", (0.6, -5.0, 1.55), (0.0, 0, 1.18), frame=int(0.9*FPS), action="Splash")


if __name__ == "__main__":
    main()
