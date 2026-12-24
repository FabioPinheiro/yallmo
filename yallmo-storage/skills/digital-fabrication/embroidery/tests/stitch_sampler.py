"""Nine-style software test card. Run in an empty directory with plain Python."""

from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts'))
from embroidery_digitizer import Cubic, EmbroideryDesign, EmbroideryObject, StitchStyle, digitize
from embroidery_export import export
from embroidery_fills import Disk, Polygon, Rails


def sampler():
    styles = StitchStyle
    lines = [EmbroideryObject(style.value, (Cubic((0, y), (5, y+5), (11, y-5), (16, y)),), style)
             for y, style in zip((22, 16, 10, 4), (styles.RUNNING, styles.ADAPTIVE, styles.DOUBLE, styles.BEAN))]
    teal = '#007868'
    orange = '#b5461b'
    frame = Polygon(((22, 0), (38, 0), (38, 12), (22, 12)),
                    (((27, 3), (33, 3), (33, 9), (27, 9)),))
    return EmbroideryDesign((*lines,
        EmbroideryObject('satin', Rails(((22, 23), (38, 23)), ((22, 20), (38, 20))), styles.SATIN, teal),
        EmbroideryObject('zigzag', Rails(((22, 18), (38, 18)), ((22, 15), (38, 15))), styles.ZIGZAG, teal),
        EmbroideryObject('frame', frame, styles.TATAMI, teal),
        EmbroideryObject('rings', Disk((48, 18), 5), styles.CONTOUR, orange),
        EmbroideryObject('spiral', Disk((48, 5), 5), styles.SPIRAL, orange),
    ))


if __name__ == '__main__':
    if any(Path('.').glob('sampler.*')):
        raise SystemExit('Use a fresh directory; sampler files already exist')
    export(Path('sampler'), digitize(sampler()), jef_plus=True)
