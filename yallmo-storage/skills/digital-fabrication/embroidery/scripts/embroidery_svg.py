"""Static stitch preview in machine units (one SVG unit = 0.1 mm)."""

from xml.etree.ElementTree import Element, ElementTree, SubElement

from embroidery_digitizer import Action


def write_svg(path, commands, runs, report):
    xs, ys = zip(*(point for _, point in commands))
    left, top = min(xs) - 20, min(ys) - 20
    width, height = max(xs) + 20 - left, max(ys) + 20 - top
    svg = Element('svg', {'xmlns': 'http://www.w3.org/2000/svg',
                          'xmlns:inkscape': 'http://www.inkscape.org/namespaces/inkscape',
                          'width': f'{width/10:g}mm', 'height': f'{height/10:g}mm',
                          'viewBox': f'{left} {top} {width} {height}'})
    SubElement(svg, 'title').text = 'Stitch plan: dots sew, dashes jump, crosses trim, squares change thread'
    SubElement(svg, 'desc').text = report

    def layer(name, label):
        return SubElement(svg, 'g', {'id': name, 'inkscape:groupmode': 'layer', 'inkscape:label': label})

    stitches = layer('stitches', 'Stitches and needle drops')
    for thread, start, drops in runs:
        points = ' '.join(f'{x},{y}' for x, y in drops)
        SubElement(stitches, 'polyline', {'points': points, 'fill': 'none', 'stroke': thread,
                                         'stroke-width': '2', 'stroke-linejoin': 'round'})
        for i, (x, y) in enumerate(drops, start):
            SubElement(stitches, 'circle', {'data-command': str(i), 'cx': str(x), 'cy': str(y),
                                           'r': '1.5', 'fill': thread, 'stroke': '#202432', 'stroke-width': '0.5'})

    travel = layer('travel', 'Jumps, trims and thread changes')
    previous = (0, 0)
    for i, (cmd, (x, y)) in enumerate(commands):
        if cmd.action is Action.JUMP:
            mark = SubElement(travel, 'line', {'x1': str(previous[0]), 'y1': str(previous[1]),
                                              'x2': str(x), 'y2': str(y), 'stroke': '#546274',
                                              'stroke-width': '1', 'stroke-dasharray': '4 3'})
        elif cmd.action is Action.TRIM:
            mark = SubElement(travel, 'path', {'d': f'M{x-3},{y-3}l6,6m-6,0l6,-6',
                                              'stroke': '#df244b', 'stroke-width': '1.5'})
        elif cmd.action is Action.CHANGE_THREAD:
            mark = SubElement(travel, 'rect', {'x': str(x-5), 'y': str(y-5), 'width': '10', 'height': '10',
                                              'stroke': cmd.thread, 'stroke-width': '2', 'fill': 'none'})
        else:
            previous = x, y
            continue
        mark.set('data-command', str(i))
        SubElement(mark, 'title').text = f'Command {i}: {cmd.action.value} {cmd.thread}'
        previous = x, y
    ElementTree(svg).write(path, encoding='utf-8', xml_declaration=True)
