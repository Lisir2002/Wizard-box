#!/usr/bin/env python3
"""生成 Wizard MagicBox 应用图标 SVG 源稿（探头猫版「墨墨」）。

产出（与 render-icons.sh 约定一致，1024 画布）：
  icon-background.svg   自适应图标背景层（满幅渐变 + 少量微光）
  icon-foreground.svg   自适应图标前景层（透明底，主体收在安全区内）
  icon-monochrome.svg   Android 13+ 主题图标（单色剪影，带镂空眼睛与星芒）
  icon-square.svg       旧式方形图标（圆角矩形底 + 完整画面）
  icon-round.svg        旧式圆形图标

画稿在 1100 单位的“画稿坐标系”里构造，再映射到 1024 画布：
  自适应前景 scale=0.625（主体落在 66dp 安全圆内），方形/圆形 scale=0.80。
"""
from pathlib import Path

OUT = Path(__file__).resolve().parent

# ---------------------------------------------------------------- 画稿参数
CX = 550            # 画稿水平中心
HEAD_CX, HEAD_CY, HEAD_RX, HEAD_RY = 550, 570, 372, 310
EYE_L, EYE_R, EYE_Y, EYE_RW, IRIS_R, PUPIL_R = 368, 732, 566, 100, 70, 33
NOSE_CX, NOSE_CY = 550, 598
STAR_CX, STAR_CY = 550, 828
RIM_CX, RIM_CY, RIM_RX, RIM_RY = 550, 806, 512, 86
OPEN_RX, OPEN_RY = 496, 78
BODY = (118, 820, 864, 306, 64)

EAR_L = "M 232 410 C 196 344 150 220 172 126 C 180 92 224 86 262 108 C 344 154 424 236 472 306 Z"
EAR_IN_L = "M 272 350 C 246 300 216 212 226 158 C 230 136 254 132 276 148 C 334 184 390 244 428 300 C 396 326 330 356 272 350 Z"
EAR_R = "M 868 410 C 904 344 950 220 928 126 C 920 92 876 86 838 108 C 756 154 676 236 628 306 Z"
EAR_IN_R = "M 828 350 C 854 300 884 212 874 158 C 870 136 846 132 824 148 C 766 184 710 244 672 300 C 704 326 770 356 828 350 Z"
      # x, y, w, h, rx

DEFS = """  <defs>
    <linearGradient id="ink" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#53568F"/><stop offset="52%" stop-color="#2E3057"/><stop offset="100%" stop-color="#1B1C36"/>
    </linearGradient>
    <linearGradient id="earL" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#565A96"/><stop offset="100%" stop-color="#262844"/>
    </linearGradient>
    <linearGradient id="earR" x1="1" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#565A96"/><stop offset="100%" stop-color="#262844"/>
    </linearGradient>
    <linearGradient id="innerL" x1="0" y1="1" x2="1" y2="0">
      <stop offset="0%" stop-color="#FFB2D2"/><stop offset="100%" stop-color="#B7A2FF"/>
    </linearGradient>
    <linearGradient id="innerR" x1="1" y1="1" x2="0" y2="0">
      <stop offset="0%" stop-color="#FFB2D2"/><stop offset="100%" stop-color="#9AD6FF"/>
    </linearGradient>
    <linearGradient id="rim" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#FFC6E0" stop-opacity="0.9"/>
      <stop offset="45%" stop-color="#A9A8D8" stop-opacity="0.28"/>
      <stop offset="100%" stop-color="#8AD8FF" stop-opacity="0.9"/>
    </linearGradient>
    <linearGradient id="rimBody" x1="0" y1="0" x2="1" y2="0">
      <stop offset="0%" stop-color="#3B3C6C"/><stop offset="50%" stop-color="#2E2F58"/><stop offset="100%" stop-color="#242547"/>
    </linearGradient>
    <linearGradient id="rimTop" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#5E5F9C"/><stop offset="100%" stop-color="#34355E"/>
    </linearGradient>
    <linearGradient id="boxBody" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#33345F"/><stop offset="100%" stop-color="#171830"/>
    </linearGradient>
    <linearGradient id="paw" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#44467A"/><stop offset="100%" stop-color="#22233F"/>
    </linearGradient>
    <linearGradient id="iris" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#4F5CD4"/><stop offset="52%" stop-color="#8D7BF2"/><stop offset="100%" stop-color="#7FD2FF"/>
    </linearGradient>
    <linearGradient id="nose" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#FFA9C4"/><stop offset="100%" stop-color="#F06292"/>
    </linearGradient>
    <linearGradient id="star" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#FFF3CF"/><stop offset="46%" stop-color="#FFD07A"/><stop offset="100%" stop-color="#DCA8FF"/>
    </linearGradient>
    <linearGradient id="starCore" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#FFFFFF"/><stop offset="100%" stop-color="#FFE7B0"/>
    </linearGradient>
    <radialGradient id="auraV" cx="50%" cy="50%" r="50%">
      <stop offset="0%" stop-color="#9B87F5" stop-opacity="0.34"/><stop offset="100%" stop-color="#9B87F5" stop-opacity="0"/>
    </radialGradient>
    <radialGradient id="auraA" cx="50%" cy="50%" r="50%">
      <stop offset="0%" stop-color="#72C7FF" stop-opacity="0.28"/><stop offset="100%" stop-color="#72C7FF" stop-opacity="0"/>
    </radialGradient>
    <radialGradient id="glowWarm" cx="50%" cy="50%" r="50%">
      <stop offset="0%" stop-color="#FFD48A" stop-opacity="0.6"/><stop offset="100%" stop-color="#FFD48A" stop-opacity="0"/>
    </radialGradient>
    <filter id="blur18" x="-60%" y="-60%" width="220%" height="220%"><feGaussianBlur stdDeviation="18"/></filter>
    <filter id="blur14" x="-80%" y="-80%" width="260%" height="260%"><feGaussianBlur stdDeviation="14"/></filter>
    <linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#2C2752"/><stop offset="46%" stop-color="#1B1C34"/><stop offset="100%" stop-color="#121327"/>
    </linearGradient>
    <radialGradient id="bgGlow1" cx="50%" cy="50%" r="50%">
      <stop offset="0%" stop-color="#9B87F5" stop-opacity="0.55"/><stop offset="100%" stop-color="#9B87F5" stop-opacity="0"/>
    </radialGradient>
    <radialGradient id="bgGlow2" cx="50%" cy="50%" r="50%">
      <stop offset="0%" stop-color="#4DB7F0" stop-opacity="0.45"/><stop offset="100%" stop-color="#4DB7F0" stop-opacity="0"/>
    </radialGradient>
  </defs>"""

BG_FULL = """<rect x="0" y="0" width="1024" height="1024" fill="url(#bg)"/>
<circle cx="210" cy="190" r="430" fill="url(#bgGlow1)"/>
<circle cx="860" cy="820" r="420" fill="url(#bgGlow2)"/>
<g fill="#FFFFFF">
  <circle cx="150" cy="286" r="3" opacity="0.45"/><circle cx="880" cy="236" r="4" opacity="0.4"/>
  <circle cx="168" cy="742" r="3.5" opacity="0.35"/><circle cx="872" cy="770" r="4.5" opacity="0.45"/>
  <path d="M900 330l5 14 14 5-14 5-5 14-5-14-14-5 14-5z" opacity="0.5" fill="#FFD48A"/>
  <path d="M132 560l4 11 11 4-11 4-4 11-4-11-11-4 11-4z" opacity="0.4" fill="#B4A0FF"/>
</g>"""

BG_SQUARE = BG_FULL.replace('<rect x="0" y="0" width="1024" height="1024" fill="url(#bg)"/>',
                            '<rect x="0" y="0" width="1024" height="1024" rx="230" fill="url(#bg)"/>')
BG_ROUND = BG_FULL.replace('<rect x="0" y="0" width="1024" height="1024" fill="url(#bg)"/>',
                           '<circle cx="512" cy="512" r="512" fill="url(#bg)"/>')

# ---------------------------------------------------------------- 前景画稿


def star_path(cx, cy, rv, rh):
    """四角星芒（内凹曲线边）。rv=纵向半径，rh=横向半径。"""
    return (f"M {cx} {cy - rv} C {cx + rh * 0.14:.1f} {cy - rv * 0.42:.1f} {cx + rh * 0.34:.1f} {cy - rh * 0.42:.1f} "
            f"{cx + rh} {cy} C {cx + rh * 0.34:.1f} {cy + rh * 0.42:.1f} {cx + rh * 0.14:.1f} {cy + rv * 0.42:.1f} "
            f"{cx} {cy + rv} C {cx - rh * 0.14:.1f} {cy + rv * 0.42:.1f} {cx - rh * 0.34:.1f} {cy + rh * 0.42:.1f} "
            f"{cx - rh} {cy} C {cx - rh * 0.34:.1f} {cy - rh * 0.42:.1f} {cx - rh * 0.14:.1f} {cy - rv * 0.42:.1f} "
            f"{cx} {cy - rv} Z")


def eye(ex, ey):
    """一只星星眼：白色眼白 + 渐变大虹膜 + 深色瞳孔 + 双高光 + 星芒反光。"""
    sx, sy = ex + 27, ey - 25
    spark = (f"M {sx} {sy - 10} L {sx + 2.8} {sy - 2.8} L {sx + 10} {sy} L {sx + 2.8} {sy + 2.8} "
             f"L {sx} {sy + 10} L {sx - 2.8} {sy + 2.8} L {sx - 10} {sy} L {sx - 2.8} {sy - 2.8} Z")
    return f"""      <circle cx="{ex}" cy="{ey}" r="{EYE_RW}" fill="#FBFAFF"/>
      <circle cx="{ex}" cy="{ey + 4}" r="{IRIS_R}" fill="url(#iris)"/>
      <circle cx="{ex}" cy="{ey + 30}" r="34" fill="#A9ECFF" opacity="0.30" filter="url(#blur14)"/>
      <circle cx="{ex}" cy="{ey + 8}" r="{PUPIL_R}" fill="#15162C"/>
      <circle cx="{ex - 26}" cy="{ey - 26}" r="22" fill="#FFFFFF"/>
      <circle cx="{ex + 25}" cy="{ey + 27}" r="11" fill="#FFFFFF" opacity="0.92"/>
      <path d="{spark}" fill="#FFFFFF"/>
      <circle cx="{ex - 28}" cy="{ey + 22}" r="5" fill="#FFFFFF" opacity="0.8"/>"""


def paw(cx, cy, mirror):
    """扒在盒沿上的小爪子：椭圆爪身 + 粉色肉垫。mirror=+1 右爪、-1 左爪。"""
    m = mirror
    tilt = -8 * -m
    return f"""  <g transform="rotate({tilt} {cx} {cy})">
    <ellipse cx="{cx}" cy="{cy}" rx="78" ry="56" fill="url(#paw)" stroke="url(#rim)" stroke-width="6"/>
    <ellipse cx="{cx}" cy="{cy + 10}" rx="31" ry="22" fill="#FF9FB8" opacity="0.95"/>
    <circle cx="{cx - 32}" cy="{cy - 22}" r="11" fill="#FF9FB8" opacity="0.95"/>
    <circle cx="{cx}" cy="{cy - 31}" r="11.5" fill="#FF9FB8" opacity="0.95"/>
    <circle cx="{cx + 32}" cy="{cy - 22}" r="11" fill="#FF9FB8" opacity="0.95"/>
  </g>"""


def cat_group():
    """猫头本体（微微歪头 -3°）：双耳、圆脸、眉眼、腮红、鼻嘴、胡须。"""
    return f"""  <g transform="rotate(-3 {CX} 640)">
    <!-- ears -->
    <path d="{EAR_L}" fill="url(#earL)"/>
    <path d="{EAR_IN_L}" fill="url(#innerL)" opacity="0.95"/>
    <path d="{EAR_L}" fill="none" stroke="url(#rim)" stroke-width="8" stroke-linecap="round"/>
    <path d="{EAR_R}" fill="url(#earR)"/>
    <path d="{EAR_IN_R}" fill="url(#innerR)" opacity="0.95"/>
    <path d="{EAR_R}" fill="none" stroke="url(#rim)" stroke-width="8" stroke-linecap="round"/>
    <!-- head -->
    <ellipse cx="{HEAD_CX}" cy="{HEAD_CY}" rx="{HEAD_RX}" ry="{HEAD_RY}" fill="url(#ink)"/>
    <ellipse cx="438" cy="392" rx="170" ry="86" fill="#FFFFFF" opacity="0.10" filter="url(#blur18)"/>
    <ellipse cx="{HEAD_CX}" cy="{HEAD_CY}" rx="{HEAD_RX}" ry="{HEAD_RY}" fill="none" stroke="url(#rim)" stroke-width="9"/>
    <!-- brows -->
    <path d="M 316 428 Q 368 406 420 426" fill="none" stroke="#7C7DB8" stroke-width="9" stroke-linecap="round" opacity="0.55"/>
    <path d="M 680 424 Q 732 404 784 426" fill="none" stroke="#7C7DB8" stroke-width="9" stroke-linecap="round" opacity="0.55"/>
    <!-- eyes -->
{eye(EYE_L, EYE_Y)}
{eye(EYE_R, EYE_Y)}
    <!-- blush -->
    <ellipse cx="268" cy="678" rx="58" ry="34" fill="#FF8FB0" opacity="0.55" filter="url(#blur14)"/>
    <ellipse cx="832" cy="678" rx="58" ry="34" fill="#FF8FB0" opacity="0.55" filter="url(#blur14)"/>
    <!-- nose -->
    <path d="M 550 626 C 528 608 514 592 517 577 C 520 562 542 561 550 576 C 558 561 580 562 583 577 C 586 592 572 608 550 626 Z" fill="url(#nose)"/>
    <ellipse cx="535" cy="578" rx="8" ry="5" fill="#FFFFFF" opacity="0.55"/>
    <!-- mouth -->
    <path d="M 550 624 L 550 640" fill="none" stroke="#F8F5FF" stroke-width="9" stroke-linecap="round"/>
    <path d="M 550 640 Q 548 664 522 664 Q 498 664 489 638" fill="none" stroke="#F8F5FF" stroke-width="10" stroke-linecap="round" stroke-linejoin="round"/>
    <path d="M 550 640 Q 552 664 578 664 Q 602 664 611 638" fill="none" stroke="#F8F5FF" stroke-width="10" stroke-linecap="round" stroke-linejoin="round"/>
    <!-- whiskers -->
    <g fill="none" stroke="#CFCBF2" stroke-width="9" stroke-linecap="round" opacity="0.55">
      <path d="M 232 640 Q 168 624 124 636"/>
      <path d="M 238 692 Q 174 690 132 706"/>
      <path d="M 868 640 Q 932 624 976 636"/>
      <path d="M 862 692 Q 926 690 968 706"/>
    </g>
  </g>"""


def foreground_art():
    """前景完整画稿（画稿坐标系）：柔光 → 盒口/盒身 → 猫头 → 前沿 → 爪 → 星芒。"""
    bx, by, bw, bh, brx = BODY
    return f"""  <circle cx="360" cy="420" r="430" fill="url(#auraV)"/>
  <circle cx="790" cy="560" r="380" fill="url(#auraA)"/>
  <!-- box: rim top, opening, body -->
  <ellipse cx="{RIM_CX}" cy="{RIM_CY}" rx="{RIM_RX}" ry="{RIM_RY}" fill="url(#rimTop)"/>
  <ellipse cx="{RIM_CX}" cy="{RIM_CY - 4}" rx="{OPEN_RX}" ry="{OPEN_RY}" fill="#101126"/>
  <rect x="{bx}" y="{by}" width="{bw}" height="{bh}" rx="{brx}" fill="url(#boxBody)"/>
  <path d="M {bx + 10} 860 L {bx + 10} {by + bh - brx}" fill="none" stroke="#8A8CC8" stroke-width="6" opacity="0.30" stroke-linecap="round"/>
  <path d="M {bx + bw - 10} 860 L {bx + bw - 10} {by + bh - brx}" fill="none" stroke="#6DC4FF" stroke-width="6" opacity="0.26" stroke-linecap="round"/>
  <path d="M {CX} 880 L {CX} {by + bh - 26}" fill="none" stroke="#0F1024" stroke-width="8" opacity="0.35" stroke-linecap="round"/>
{cat_group()}
  <!-- box: front lip -->
  <path d="M {RIM_CX - RIM_RX} {RIM_CY} A {RIM_RX} {RIM_RY} 0 0 0 {RIM_CX + RIM_RX} {RIM_CY} Z" fill="url(#rimBody)"/>
  <path d="M {RIM_CX - RIM_RX} {RIM_CY} A {RIM_RX} {RIM_RY} 0 0 0 {RIM_CX + RIM_RX} {RIM_CY}" fill="none" stroke="url(#rim)" stroke-width="9" stroke-linecap="round"/>
  <path d="M {RIM_CX - 300} 888 Q {RIM_CX} 928 {RIM_CX + 300} 888" fill="none" stroke="#0F1024" stroke-width="10" opacity="0.25" stroke-linecap="round"/>
  <!-- paws -->
{paw(258, 800, -1)}
{paw(842, 800, 1)}
  <!-- chest star -->
  <circle cx="{STAR_CX}" cy="{STAR_CY}" r="170" fill="url(#glowWarm)" opacity="0.85"/>
  <path d="{star_path(STAR_CX, STAR_CY, 116, 88)}" fill="url(#star)"/>
  <path d="{star_path(STAR_CX, STAR_CY, 58, 44)}" fill="url(#starCore)" opacity="0.92"/>
  <path d="M {STAR_CX} {STAR_CY - 116} L {STAR_CX} {STAR_CY} L {STAR_CX + 88} {STAR_CY} Z" fill="#FFFFFF" opacity="0.18"/>"""


def fg_transform(scale):
    return f'translate(512,512) scale({scale}) translate({-CX},{-CX})'


def svg_wrap(body):
    return ('<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024" viewBox="0 0 1024 1024">\n'
            f'{DEFS}\n{body}\n</svg>\n')


def mono_content():
    """单色层：白色剪影 + 镂空。用 mask 挖出眼睛、鼻子、星芒留白与盒沿分界线。"""
    eye_l, eye_r = EYE_L, EYE_R
    return f"""<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024" viewBox="0 0 1024 1024">
  <defs>
    <mask id="monoCut" maskUnits="userSpaceOnUse" x="-200" y="-200" width="1600" height="1600">
      <rect x="-200" y="-200" width="1600" height="1600" fill="#FFFFFF"/>
      <!-- eye cutouts -->
      <circle cx="{eye_l}" cy="{EYE_Y}" r="92" fill="#000000"/>
      <circle cx="{eye_r}" cy="{EYE_Y}" r="92" fill="#000000"/>
      <!-- nose cutout -->
      <path d="M 550 640 C 520 616 502 594 507 574 C 512 554 544 552 550 572 C 556 552 588 554 593 574 C 598 594 580 616 550 640 Z" fill="#000000"/>
      <!-- star halo cutout -->
      <path d="{star_path(STAR_CX, STAR_CY, 150, 116)}" fill="#000000"/>
      <!-- lip separation line -->
      <path d="M 14 {RIM_CY} A {RIM_RX - 4} {RIM_RY - 2} 0 0 0 1086 {RIM_CY}" fill="none" stroke="#000000" stroke-width="20"/>
    </mask>
  </defs>
  <g transform="{fg_transform(0.625)}">
    <g mask="url(#monoCut)" fill="#FFFFFF">
      <path d="{EAR_L}"/>
      <path d="{EAR_R}"/>
      <ellipse cx="{HEAD_CX}" cy="{HEAD_CY}" rx="{HEAD_RX}" ry="{HEAD_RY}"/>
      <ellipse cx="{RIM_CX}" cy="{RIM_CY}" rx="{RIM_RX}" ry="{RIM_RY}"/>
      <ellipse cx="258" cy="800" rx="78" ry="56"/>
      <ellipse cx="842" cy="800" rx="78" ry="56"/>
    </g>
    <!-- eye sparkles -->
    <circle cx="{eye_l - 26}" cy="{EYE_Y - 26}" r="20" fill="#FFFFFF"/>
    <circle cx="{eye_r - 26}" cy="{EYE_Y - 26}" r="20" fill="#FFFFFF"/>
    <!-- star -->
    <path d="{star_path(STAR_CX, STAR_CY, 116, 88)}" fill="#FFFFFF"/>
  </g>
</svg>
"""


def main():
    fg = f'<g transform="{fg_transform(0.625)}">\n{foreground_art()}\n</g>'
    sq = f'<g transform="{fg_transform(0.80)}">\n{foreground_art()}\n</g>'

    (OUT / "icon-background.svg").write_text(svg_wrap(BG_FULL), encoding="utf-8")
    (OUT / "icon-foreground.svg").write_text(svg_wrap(fg), encoding="utf-8")
    (OUT / "icon-monochrome.svg").write_text(mono_content(), encoding="utf-8")
    (OUT / "icon-square.svg").write_text(svg_wrap(BG_SQUARE + "\n" + sq), encoding="utf-8")
    (OUT / "icon-round.svg").write_text(svg_wrap(BG_ROUND + "\n" + sq), encoding="utf-8")
    print("已生成 5 份 SVG 源稿")


if __name__ == "__main__":
    main()