import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import Valise

// Instant Quick Look preview overlay (Space): images, text/Markdown/code, multi-page PDFs, and file summary.
// Up/Down or Left/Right step through neighboring files; Enter opens in default app; Space/Esc closes.
Rectangle {
    id: ql

    property var fileEntries: []
    property int fileIndex: -1

    signal closed()
    signal openRequested(string relPath)

    readonly property var currentItem: (fileIndex >= 0 && fileIndex < fileEntries.length) ? fileEntries[fileIndex] : null
    readonly property string ext: currentItem ? String(currentItem.ext || "").toLowerCase() : ""
    readonly property bool isImage: ["png", "jpg", "jpeg", "webp", "gif", "svg", "bmp"].indexOf(ext) >= 0
    readonly property bool isPdf: ext === "pdf"
    readonly property bool looksText: ["txt", "md", "markdown", "json", "toml", "yaml", "yml", "csv", "log",
                                       "xml", "ini", "conf", "cfg", "env", "sh", "bash", "zsh", "py", "rs",
                                       "kt", "kts", "java", "js", "ts", "tsx", "jsx", "c", "h", "cpp", "hpp",
                                       "go", "html", "css", "sql", "gradle", "cmake", "qml", "rb", "lua",
                                       "gitignore", "dockerfile"].indexOf(ext) >= 0

    property bool textReady: false
    property string textBody: ""
    property bool textTruncated: false
    property var pdfPages: []
    property bool pdfLoading: false
    property string pdfError: ""

    function loadCurrent() {
        textReady = false;
        textBody = "";
        textTruncated = false;
        pdfPages = [];
        pdfLoading = false;
        pdfError = "";
        if (!currentItem) {
            Daemon.clearPdfPreview();
            return;
        }
        if (isPdf) {
            pdfLoading = true;
            Daemon.requestPdfPreview(currentItem.rel_path, 8);
            return;
        }
        Daemon.clearPdfPreview();
        if (looksText || (!isImage && String(currentItem.name || "").indexOf(".") < 0 && Number(currentItem.size || 0) <= 131072)) {
            const res = Daemon.readTextPreview(currentItem.rel_path, 131072);
            if (res && res.ok) {
                textReady = true;
                textBody = String(res.text || "");
                textTruncated = !!res.truncated;
            }
        }
    }

    function step(delta) {
        if (fileEntries.length <= 1) return;
        const next = Math.max(0, Math.min(fileEntries.length - 1, fileIndex + delta));
        if (next !== fileIndex) {
            fileIndex = next;
        }
    }

    function dismiss() {
        Daemon.clearPdfPreview();
        closed();
    }

    onFileIndexChanged: loadCurrent()
    onVisibleChanged: if (visible) loadCurrent(); else Daemon.clearPdfPreview()

    Connections {
        target: Daemon
        function onPdfPreviewReady(relPath, pageUrls, error) {
            if (!ql.currentItem || ql.currentItem.rel_path !== relPath) return;
            ql.pdfLoading = false;
            ql.pdfPages = pageUrls || [];
            ql.pdfError = error || "";
        }
    }

    visible: currentItem !== null
    anchors.fill: parent
    color: Qt.rgba(0.02, 0.02, 0.03, 0.86)
    focus: visible
    z: 75

    Keys.onEscapePressed: ql.dismiss()
    Keys.onPressed: function(ev) {
        if (ev.key === Qt.Key_Space) {
            ql.dismiss();
            ev.accepted = true;
        } else if (ev.key === Qt.Key_Return || ev.key === Qt.Key_Enter) {
            if (ql.currentItem) {
                const rel = ql.currentItem.rel_path;
                ql.dismiss();
                ql.openRequested(rel);
            }
            ev.accepted = true;
        } else if (ev.key === Qt.Key_Left) {
            ql.step(-1);
            ev.accepted = true;
        } else if (ev.key === Qt.Key_Right) {
            ql.step(1);
            ev.accepted = true;
        } else if (ev.key === Qt.Key_Up && !ql.isPdf && !ql.textReady) {
            ql.step(-1);
            ev.accepted = true;
        } else if (ev.key === Qt.Key_Down && !ql.isPdf && !ql.textReady) {
            ql.step(1);
            ev.accepted = true;
        }
    }

    MouseArea {
        anchors.fill: parent
        onClicked: ql.dismiss()
    }

    Rectangle {
        anchors.centerIn: parent
        width: Math.min(1040, parent.width - 48)
        height: Math.min(740, parent.height - 48)
        radius: Math.max(8, Theme.radius)
        color: Theme.surface
        border.width: 1
        border.color: Theme.border
        clip: true

        MouseArea { anchors.fill: parent }

        ColumnLayout {
            anchors.fill: parent
            spacing: 0

            // Sleek Folio-style Quick Look Header
            Rectangle {
                Layout.fillWidth: true
                Layout.preferredHeight: 54
                color: Theme.surface
                Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border; opacity: 0.7 }

                RowLayout {
                    anchors.fill: parent
                    anchors.leftMargin: 18
                    anchors.rightMargin: 12
                    spacing: 10

                    ColumnLayout {
                        Layout.fillWidth: true
                        Layout.minimumWidth: 0
                        spacing: 1
                        Text {
                            text: ql.currentItem ? ql.currentItem.name : ""
                            color: Theme.foreground
                            font.pixelSize: 14
                            font.weight: Font.DemiBold
                            elide: Text.ElideMiddle
                            Layout.fillWidth: true
                        }
                        Text {
                            text: ql.currentItem
                                  ? (Daemon.formatBytes(ql.currentItem.size)
                                     + (Number(ql.currentItem.mtime_ms || 0) > 0
                                        ? (" · " + Daemon.formatDate(ql.currentItem.mtime_ms))
                                        : ""))
                                  : ""
                            color: Theme.muted
                            font.pixelSize: 12
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }
                    }

                    Text {
                        visible: ql.fileEntries.length > 1
                        text: (ql.fileIndex + 1) + " of " + ql.fileEntries.length
                        color: Theme.muted
                        font.pixelSize: 12
                        font.family: "monospace"
                    }

                    // Prev / Next arrows
                    Rectangle {
                        visible: ql.fileEntries.length > 1
                        Layout.preferredWidth: 28
                        Layout.preferredHeight: 28
                        radius: Math.min(6, Math.max(4, Theme.radius))
                        color: prevMa.containsMouse && ql.fileIndex > 0 ? Theme.surfaceAlt : "transparent"
                        opacity: ql.fileIndex > 0 ? 1.0 : 0.32
                        Glyph { anchors.centerIn: parent; name: "back"; size: 15; color: Theme.foreground }
                        MouseArea {
                            id: prevMa
                            anchors.fill: parent
                            hoverEnabled: true
                            enabled: ql.fileIndex > 0
                            cursorShape: Qt.PointingHandCursor
                            onClicked: ql.step(-1)
                        }
                    }
                    Rectangle {
                        visible: ql.fileEntries.length > 1
                        Layout.preferredWidth: 28
                        Layout.preferredHeight: 28
                        radius: Math.min(6, Math.max(4, Theme.radius))
                        color: nextMa.containsMouse && ql.fileIndex + 1 < ql.fileEntries.length ? Theme.surfaceAlt : "transparent"
                        opacity: ql.fileIndex + 1 < ql.fileEntries.length ? 1.0 : 0.32
                        Glyph { anchors.centerIn: parent; name: "forward"; size: 15; color: Theme.foreground }
                        MouseArea {
                            id: nextMa
                            anchors.fill: parent
                            hoverEnabled: true
                            enabled: ql.fileIndex + 1 < ql.fileEntries.length
                            cursorShape: Qt.PointingHandCursor
                            onClicked: ql.step(1)
                        }
                    }

                    // Copy text button (when showing text)
                    Rectangle {
                        visible: ql.textReady && ql.textBody.length > 0
                        Layout.preferredWidth: 28
                        Layout.preferredHeight: 28
                        radius: Math.min(6, Math.max(4, Theme.radius))
                        color: copyMa.containsMouse ? Theme.surfaceAlt : "transparent"
                        Glyph { anchors.centerIn: parent; name: "copy"; size: 15; color: Theme.foreground }
                        MouseArea {
                            id: copyMa
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: Daemon.copyText(ql.textBody)
                        }
                        ToolTip.visible: copyMa.containsMouse
                        ToolTip.text: "Copy text"
                    }

                    // Open in default app
                    Rectangle {
                        Layout.preferredWidth: openRow.implicitWidth + 18
                        Layout.preferredHeight: 28
                        radius: Math.min(7, Math.max(4, Theme.radius))
                        color: openBtnMa.containsMouse ? Qt.lighter(Theme.accent, 1.08) : Theme.accent
                        Row {
                            id: openRow
                            anchors.centerIn: parent
                            spacing: 6
                            Glyph { anchors.verticalCenter: parent.verticalCenter; name: "open"; size: 13; color: Theme.onAccent }
                            Text {
                                anchors.verticalCenter: parent.verticalCenter
                                text: "Open"
                                color: Theme.onAccent
                                font.pixelSize: 12
                                font.weight: Font.DemiBold
                            }
                        }
                        MouseArea {
                            id: openBtnMa
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: {
                                if (ql.currentItem) {
                                    const rel = ql.currentItem.rel_path;
                                    ql.dismiss();
                                    ql.openRequested(rel);
                                }
                            }
                        }
                    }

                    Rectangle {
                        Layout.preferredWidth: 28
                        Layout.preferredHeight: 28
                        radius: Math.min(6, Math.max(4, Theme.radius))
                        color: closeMa.containsMouse ? Theme.surfaceAlt : "transparent"
                        Glyph { anchors.centerIn: parent; name: "close"; size: 15; color: Theme.muted }
                        MouseArea {
                            id: closeMa
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: ql.dismiss()
                        }
                    }
                }
            }

            // Preview Body
            Rectangle {
                Layout.fillWidth: true
                Layout.fillHeight: true
                color: Theme.background
                clip: true

                // 1. Image Preview
                Image {
                    visible: ql.isImage && ql.currentItem !== null
                    anchors.fill: parent
                    anchors.margins: 18
                    source: (ql.isImage && ql.currentItem) ? Daemon.driveItemUrl(ql.currentItem.rel_path) : ""
                    fillMode: Image.PreserveAspectFit
                    asynchronous: true
                    smooth: true
                    cache: false
                }

                // 2. Text / Markdown / Code Preview
                ScrollView {
                    visible: ql.textReady && !ql.isImage && !ql.isPdf
                    anchors.fill: parent
                    anchors.margins: 16
                    clip: true
                    contentWidth: availableWidth

                    TextArea {
                        readOnly: true
                        selectByMouse: true
                        wrapMode: TextEdit.Wrap
                        text: ql.textBody + (ql.textTruncated ? "\n\n— Preview truncated at 128 KB (press Enter to open full file) —" : "")
                        color: Theme.foreground
                        font.family: "monospace"
                        font.pixelSize: 13
                        background: Item {}
                    }
                }

                // 3. Multi-page PDF Preview (async via pdftoppm)
                Item {
                    visible: ql.isPdf
                    anchors.fill: parent

                    Text {
                        visible: ql.pdfLoading
                        anchors.centerIn: parent
                        text: "Rendering PDF preview…"
                        color: Theme.muted
                        font.pixelSize: 13
                    }

                    Text {
                        visible: !ql.pdfLoading && ql.pdfPages.length === 0 && ql.pdfError.length > 0
                        anchors.centerIn: parent
                        text: ql.pdfError
                        color: Theme.muted
                        font.pixelSize: 13
                    }

                    ListView {
                        visible: !ql.pdfLoading && ql.pdfPages.length > 0
                        anchors.fill: parent
                        anchors.margins: 16
                        spacing: 14
                        clip: true
                        model: ql.pdfPages
                        ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

                        delegate: Item {
                            required property string modelData
                            width: ListView.view.width
                            height: pageImg.status === Image.Ready && pageImg.implicitWidth > 0
                                    ? Math.round(Math.min(width - 24, 780) * (pageImg.implicitHeight / pageImg.implicitWidth))
                                    : 420
                            Rectangle {
                                anchors.centerIn: parent
                                width: Math.min(parent.width - 24, 780)
                                height: parent.height
                                radius: 4
                                color: "#FFFFFF"
                                clip: true
                                Image {
                                    id: pageImg
                                    anchors.fill: parent
                                    source: modelData
                                    fillMode: Image.PreserveAspectFit
                                    asynchronous: true
                                    smooth: true
                                    cache: false
                                }
                            }
                        }
                    }
                }

                // 4. Generic File Summary Fallback
                ColumnLayout {
                    visible: !ql.isImage && !ql.isPdf && !ql.textReady && ql.currentItem !== null
                    anchors.centerIn: parent
                    spacing: 12
                    Glyph {
                        Layout.alignment: Qt.AlignHCenter
                        Layout.preferredWidth: 48
                        Layout.preferredHeight: 48
                        size: 48
                        strokeWidth: 1.3
                        color: Theme.accent
                        name: {
                            const e = ql.ext;
                            if (["mp4", "mkv", "mov", "webm"].indexOf(e) >= 0) return "videos";
                            if (["mp3", "flac", "wav", "ogg", "m4a"].indexOf(e) >= 0) return "music";
                            if (["zip", "tar", "gz", "7z", "zst"].indexOf(e) >= 0) return "archive";
                            return "file";
                        }
                    }
                    Text {
                        Layout.alignment: Qt.AlignHCenter
                        text: ql.currentItem ? ql.currentItem.name : ""
                        color: Theme.foreground
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    Text {
                        Layout.alignment: Qt.AlignHCenter
                        text: ql.currentItem
                              ? (Daemon.formatBytes(ql.currentItem.size) + " · Press Enter to open with default app")
                              : ""
                        color: Theme.muted
                        font.pixelSize: 12
                    }
                }
            }
        }
    }
}
