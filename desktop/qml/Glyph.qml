import QtQuick
import QtQuick.Shapes
import Valise

// Unified 24x24 monochrome stroke-matched line icon family (never hijacked by color emoji fonts).
// Corner sharpness adapts automatically to the desktop's rounding radius.
Item {
    id: glyph

    property string name: "file"
    property color color: Theme.muted
    property int size: 16
    property real strokeWidth: 1.65

    implicitWidth: size
    implicitHeight: size

    readonly property real cornerR: Theme.radius > 0 ? 2 : 0

    function circle(cx, cy, r) {
        return "M" + (cx - r) + " " + cy
             + "a" + r + " " + r + " 0 1 0 " + (2 * r) + " 0"
             + "a" + r + " " + r + " 0 1 0 " + (-2 * r) + " 0";
    }

    function box(x, y, w, h, rad) {
        if (rad <= 0) {
            return "M" + x + " " + y + "h" + w + "v" + h + "h" + (-w) + "z";
        }
        const x2 = x + w;
        const y2 = y + h;
        return "M" + (x + rad) + " " + y + "H" + (x2 - rad)
             + "Q" + x2 + " " + y + " " + x2 + " " + (y + rad)
             + "V" + (y2 - rad) + "Q" + x2 + " " + y2 + " " + (x2 - rad) + " " + y2
             + "H" + (x + rad) + "Q" + x + " " + y2 + " " + x + " " + (y2 - rad)
             + "V" + (y + rad) + "Q" + x + " " + y + " " + (x + rad) + " " + y + "Z";
    }

    function page() {
        if (cornerR <= 0) {
            return "M6 3h8l4 4v14H6zM14 3v4h4";
        }
        return "M8 3H14L18 7V19Q18 21 16 21H8Q6 21 6 19V5Q6 3 8 3ZM14 3v4h4";
    }

    function folderBox() {
        if (cornerR <= 0) {
            return "M3 6h7l2 2h9v11H3z";
        }
        return "M3 8Q3 6 5 6H10L12 8H19Q21 8 21 10V17Q21 19 19 19H5Q3 19 3 17Z";
    }

    readonly property string svgPath: {
        switch (name) {
        case "folder": return folderBox();
        case "folder-plus": return folderBox() + "M12 11v5M9.5 13.5h5";
        case "vault": return box(4, 4, 16, 16, cornerR) + circle(12, 12, 3.2) + "M12 8.8V7M12 17v-1.8M8.8 12H7M17 12h-1.8";
        case "pairing": return circle(7.5, 12, 3) + circle(16.5, 12, 3) + "M10.5 12h3";
        case "trash": return "M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 11v5M14 11v5";
        case "settings":
            return circle(12, 12, 3.25)
                 + "M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33"
                 + "a1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09a1.65 1.65 0 0 0-1.08-1.51"
                 + "a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82"
                 + "a1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09a1.65 1.65 0 0 0 1.51-1.08"
                 + "a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9"
                 + "a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51"
                 + "a1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9"
                 + "a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z";
        case "documents":
        case "pdf": return page() + "M9 12h6M9 16h6";
        case "pictures": return box(3, 5, 18, 14, cornerR) + "M3 16l5-5 4 4 3-3 6 6" + circle(16, 9, 1.5);
        case "videos": return box(3, 5, 18, 14, cornerR) + "M10 9v6l5-3z";
        case "music": return "M9 17V5l11-2v12" + circle(6.5, 17, 2.5) + circle(17.5, 15, 2.5);
        case "code": return "M8 8l-4 4 4 4M16 8l4 4-4 4M13.5 6l-3 12";
        case "archive": return box(3, 4, 18, 16, cornerR) + "M3 9h18M12 9v8M9.5 12h2.5M12 15h2.5";
        case "back": return "M15 6l-6 6 6 6";
        case "forward": return "M9 6l6 6-6 6";
        case "up": return "M6 15l6-6 6 6";
        case "search": return circle(10.5, 10.5, 6.5) + "M15.3 15.3L20.5 20.5";
        case "sort": return "M6 4v16M3 17l3 3 3-3M12 7h9M12 12h6.5M12 17h4";
        case "upload": return "M12 15V4M7 9l5-5 5 5M4 20h16";
        case "plus": return "M12 5v14M5 12h14";
        case "close": return "M6 6l12 12M18 6L6 18";
        case "check": return "M5 12l5 5 9-10";
        case "open": return "M14 4h6v6M20 4l-9 9M18 14v6H4V6h6";
        case "preview": return "M2 12s3.8-6 10-6 10 6 10 6-3.8 6-10 6-10-6-10-6z" + circle(12, 12, 2.6);
        case "rename": return "M16.5 3.5l4 4L8 20H4v-4L16.5 3.5z";
        case "move": return "M5 7v8h12M13 11l4 4-4 4";
        case "copy": return box(9, 9, 11, 11, cornerR) + "M5 15H4V4h11v1";
        case "refresh": return "M20 12a8 8 0 1 1-2.3-5.7M20 4v5h-5";
        case "keyboard": return box(3, 6, 18, 12, cornerR) + "M7 10h1M11 10h2M16 10h1M8 14h8";
        case "wifi": return "M5 10.5a10 10 0 0 1 14 0M8.2 13.8a5.5 5.5 0 0 1 7.6 0" + circle(12, 17.5, 1.1);
        default: return page();
        }
    }

    Shape {
        anchors.fill: parent
        preferredRendererType: Shape.CurveRenderer
        ShapePath {
            strokeColor: glyph.color
            fillColor: "transparent"
            strokeWidth: glyph.strokeWidth
            capStyle: Theme.radius > 0 ? ShapePath.RoundCap : ShapePath.SquareCap
            joinStyle: Theme.radius > 0 ? ShapePath.RoundJoin : ShapePath.MiterJoin
            scale: Qt.size(glyph.size / 24.0, glyph.size / 24.0)
            PathSvg { path: glyph.svgPath }
        }
    }
}
