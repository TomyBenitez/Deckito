"""Genera assets/deckito.ico con el mismo dibujo que el ícono de la app Android
(android/app/src/main/res/drawable/ic_launcher_foreground.xml, viewport 108).

Uso: python assets/make_icon.py   (necesita Pillow)
"""
from pathlib import Path

from PIL import Image, ImageDraw

SS = 4  # supermuestreo para bordes suaves
BASE = 108


def draw(size: int) -> Image.Image:
    big = size * SS
    k = big / BASE
    im = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)

    def rr(x, y, w, h, r, fill):
        d.rounded_rectangle([x * k, y * k, (x + w) * k, (y + h) * k], radius=r * k, fill=fill)

    rr(4, 4, 100, 100, 18, "#181A20")      # fondo (cuadrado redondeado)
    rr(22, 34, 64, 40, 7, "#3A3E49")       # marco del celular
    rr(26, 38, 56, 32, 4, "#0E0F12")       # pantalla
    rr(29, 41, 17, 26, 3, "#4F8CFF")       # widget azul
    cx, cy = 37.5 * k, 54 * k              # anillo
    d.ellipse([cx - 5.5 * k, cy - 5.5 * k, cx + 5.5 * k, cy + 5.5 * k], fill="#0E0F12")
    d.ellipse([cx - 3 * k, cy - 3 * k, cx + 3 * k, cy + 3 * k], fill="#4F8CFF")
    rr(49, 41, 30, 11, 3, "#3DDC84")       # widget verde
    rr(49, 56, 30, 11, 3, "#FFC23D")       # widget amarillo
    return im.resize((size, size), Image.LANCZOS)


if __name__ == "__main__":
    out = Path(__file__).with_name("deckito.ico")
    sizes = [16, 20, 24, 32, 40, 48, 64, 128, 256]
    imgs = [draw(s) for s in sizes]
    imgs[-1].save(out, format="ICO", sizes=[(s, s) for s in sizes], append_images=imgs[:-1])
    draw(256).save(out.with_name("deckito-256.png"))
    print("ok:", out)
