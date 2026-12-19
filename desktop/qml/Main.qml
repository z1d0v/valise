import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import Valise

ApplicationWindow {
    id: root
    visible: true
    width: 1120
    height: 720
    minimumWidth: 460
    minimumHeight: 420
    title: "Valise"
    color: Theme.background

    readonly property bool compactRail: root.width < 820
    readonly property int pageMargin: compactRail ? 16 : 28

    // 0 = Files, 1 = Sync, 2 = Pairing
    property int currentTab: 0
    property bool showManualIp: false
    property bool showNewFolderBar: false
    property string previewImageRel: ""
    property string previewImageName: ""
    property string pendingDeletePath: ""
    property string pendingDeleteName: ""
    property bool pendingDeleteIsDir: false

    function isImageExt(ext) {
        return ["png", "jpg", "jpeg", "webp", "gif", "svg", "bmp"].indexOf((ext || "").toLowerCase()) >= 0;
    }

    function isTrusted(devId) {
        for (let i = 0; i < Daemon.trustedPeers.length; i++) {
            if (Daemon.trustedPeers[i].device_id === devId) return true;
        }
        return false;
    }

    function findDiscovered(devId) {
        for (let i = 0; i < Daemon.discoveredPeers.length; i++) {
            if (Daemon.discoveredPeers[i].device_id === devId) return Daemon.discoveredPeers[i];
        }
        return null;
    }

    function unpairedDiscoveredPeers() {
        const trustedCount = Daemon.trustedPeers.length;
        let out = [];
        for (let i = 0; i < Daemon.discoveredPeers.length; i++) {
            const p = Daemon.discoveredPeers[i];
            if (trustedCount === 0 || !isTrusted(p.device_id)) out.push(p);
        }
        return out;
    }

    function fileIconGlyph(isDir, ext) {
        if (isDir) return "▣";
        if (["png", "jpg", "jpeg", "webp", "gif", "svg", "heic"].indexOf(ext) >= 0) return "◫";
        if (["mp4", "mkv", "mov", "webm"].indexOf(ext) >= 0) return "▶";
        if (["mp3", "flac", "wav", "ogg", "m4a"].indexOf(ext) >= 0) return "♪";
        if (["pdf"].indexOf(ext) >= 0) return "▤";
        if (["zip", "tar", "gz", "7z", "zst"].indexOf(ext) >= 0) return "◰";
        return "▫";
    }

    function fileIconColor(isDir, ext) {
        if (isDir) return Theme.accent;
        if (["png", "jpg", "jpeg", "webp", "gif", "svg"].indexOf(ext) >= 0) return Theme.success;
        if (["pdf"].indexOf(ext) >= 0) return Theme.danger;
        if (["mp4", "mkv", "mov", "webm", "mp3", "flac"].indexOf(ext) >= 0) return Theme.warning;
        return Theme.muted;
    }

    function totalVaultFiles() {
        let n = 0;
        for (let i = 0; i < Daemon.folders.length; i++) n += (Daemon.folders[i].file_count || 0);
        return n;
    }

    function totalVaultBytes() {
        let b = 0;
        for (let i = 0; i < Daemon.folders.length; i++) b += (Daemon.folders[i].total_bytes || 0);
        return b;
    }

    component ActionBtn: Button {
        property bool primary: false
        property bool subtle: false
        property bool positive: false
        property bool danger: false
        property bool dangerSolid: false
        implicitHeight: 32
        leftPadding: 12
        rightPadding: 12
        hoverEnabled: true
        font.pixelSize: 13
        font.weight: primary || positive || dangerSolid ? Font.DemiBold : Font.Medium
        MouseArea {
            anchors.fill: parent
            acceptedButtons: Qt.NoButton
            cursorShape: Qt.PointingHandCursor
        }
        contentItem: Text {
            text: parent.text
            font: parent.font
            color: parent.dangerSolid
                   ? "#FFFFFF"
                   : (parent.primary || parent.positive
                      ? Theme.onAccent
                      : (parent.danger ? Theme.danger : Theme.foreground))
            horizontalAlignment: Text.AlignHCenter
            verticalAlignment: Text.AlignVCenter
        }
        background: Rectangle {
            radius: 8
            color: parent.dangerSolid
                   ? (parent.hovered ? Qt.lighter(Theme.danger, 1.08) : Theme.danger)
                   : parent.primary
                     ? (parent.hovered ? Qt.lighter(Theme.accent, 1.08) : Theme.accent)
                     : parent.positive
                       ? (parent.hovered ? Qt.lighter(Theme.success, 1.08) : Theme.success)
                       : parent.subtle
                         ? (parent.hovered
                            ? (parent.danger
                               ? Qt.rgba(Theme.danger.r, Theme.danger.g, Theme.danger.b, 0.18)
                               : Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.10))
                            : "transparent")
                         : (parent.hovered ? Theme.surfaceAlt : Theme.surface)
            border.width: (parent.primary || parent.positive || parent.dangerSolid)
                          ? 0
                          : (parent.subtle ? (parent.hovered && parent.danger ? 1 : 0) : 1)
            border.color: parent.danger ? Theme.danger : Theme.border
        }
    }

    component CleanCard: Rectangle {
        color: Theme.surface
        radius: 12
        border.width: 1
        border.color: Theme.border
    }

    RowLayout {
        anchors.fill: parent
        spacing: 0

        // === ADAPTIVE SIDEBAR (200px wide -> 64px minimalist icon rail when tiled/narrow) ===
        Rectangle {
            Layout.preferredWidth: root.compactRail ? 64 : 204
            Layout.minimumWidth: root.compactRail ? 64 : 204
            Layout.fillHeight: true
            color: Theme.surface

            Rectangle {
                anchors.right: parent.right
                width: 1
                height: parent.height
                color: Theme.border
            }

            ColumnLayout {
                anchors.fill: parent
                anchors.margins: root.compactRail ? 10 : 16
                spacing: 4

                // Brand: Vault Monogram Logo #2 + wide-tracked VALISE wordmark
                RowLayout {
                    spacing: 10
                    Layout.alignment: root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft
                    Layout.leftMargin: root.compactRail ? 0 : 6
                    Layout.topMargin: 4
                    Layout.bottomMargin: 18
                    Image {
                        source: "qrc:/qt/qml/Valise/qml/valise-logo.svg"
                        sourceSize.width: 30
                        sourceSize.height: 30
                        width: 30
                        height: 30
                        smooth: true
                    }
                    Text {
                        visible: !root.compactRail
                        text: "V A L I S E"
                        color: Theme.accent
                        font.pixelSize: 13
                        font.weight: Font.DemiBold
                    }
                }

                // Primary 3 Navigation Items: Files, Sync, Pairing
                Repeater {
                    model: [
                        { label: "Files", icon: "▣" },
                        { label: "Sync", icon: "↻" },
                        { label: "Pairing", icon: "◎" }
                    ]
                    delegate: Rectangle {
                        required property int index
                        required property var modelData
                        Layout.fillWidth: true
                        height: 40
                        radius: 9
                        color: root.currentTab === index
                               ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                               : (navHover.containsMouse ? Theme.surfaceAlt : "transparent")

                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.compactRail ? 0 : 12
                            anchors.rightMargin: root.compactRail ? 0 : 12
                            spacing: 10
                            Text {
                                text: modelData.icon
                                color: root.currentTab === index ? Theme.accent : Theme.muted
                                font.pixelSize: root.compactRail ? 16 : 14
                                Layout.alignment: Qt.AlignVCenter | (root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft)
                                Layout.fillWidth: root.compactRail
                                horizontalAlignment: root.compactRail ? Text.AlignHCenter : Text.AlignLeft
                            }
                            Text {
                                visible: !root.compactRail
                                text: modelData.label
                                color: root.currentTab === index ? Theme.foreground : Theme.muted
                                font.pixelSize: 14
                                font.weight: root.currentTab === index ? Font.DemiBold : Font.Normal
                                Layout.fillWidth: true
                            }
                            // Quiet notification dot for pending pairing or conflicts
                            Rectangle {
                                visible: !root.compactRail && ((index === 2 && Daemon.pendingPairs.length > 0)
                                         || (index === 1 && Daemon.conflicts.length > 0))
                                width: 8
                                height: 8
                                radius: 4
                                color: Theme.warning
                            }
                        }

                        // Compact-mode notification badge dot
                        Rectangle {
                            visible: root.compactRail && ((index === 2 && Daemon.pendingPairs.length > 0)
                                     || (index === 1 && Daemon.conflicts.length > 0))
                            anchors.top: parent.top
                            anchors.right: parent.right
                            anchors.margins: 7
                            width: 7
                            height: 7
                            radius: 4
                            color: Theme.warning
                        }

                        MouseArea {
                            id: navHover
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: {
                                root.currentTab = index;
                                if (index === 0) Daemon.refreshFiles();
                            }
                        }
                        ToolTip.visible: root.compactRail && navHover.containsMouse
                        ToolTip.text: modelData.label
                    }
                }

                Item { Layout.fillHeight: true }

                // Subtle bottom storage + device footer
                ColumnLayout {
                    Layout.fillWidth: true
                    Layout.leftMargin: root.compactRail ? 0 : 8
                    Layout.rightMargin: root.compactRail ? 0 : 8
                    Layout.bottomMargin: 4
                    spacing: 4

                    RowLayout {
                        Layout.alignment: root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft
                        spacing: 6
                        Rectangle {
                            width: 8
                            height: 8
                            radius: 4
                            color: Daemon.connected
                                   ? (Daemon.progress.active ? Theme.accent : Theme.success)
                                   : Theme.danger
                        }
                        Text {
                            visible: !root.compactRail
                            text: !Daemon.connected
                                  ? "Starting..."
                                  : (Daemon.progress.active ? "Syncing..." : Daemon.deviceName)
                            color: Theme.muted
                            font.pixelSize: 11
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }
                    }
                    Text {
                        visible: !root.compactRail
                        text: root.totalVaultFiles() + " files • " + Daemon.formatBytes(root.totalVaultBytes())
                        color: Theme.muted
                        font.pixelSize: 11
                        opacity: 0.75
                        elide: Text.ElideRight
                        Layout.fillWidth: true
                    }
                }
            }
        }

        // === MAIN VIEWPORT ===
        StackLayout {
            id: mainStack
            readonly property bool stackToolbar: width < 680
            readonly property bool hideModifiedCol: width < 560
            Layout.fillWidth: true
            Layout.minimumWidth: 0
            Layout.fillHeight: true
            clip: true
            currentIndex: root.currentTab

            // =================================================================
            // TAB 0: FILES (RESPONSIVE PROTON DRIVE FILE & FOLDER BROWSER)
            // =================================================================
            ColumnLayout {
                spacing: 0

                // Responsive Toolbar: single row when wide, clean 2-row wrap when tiled/narrow (buttons NEVER clip!)
                Rectangle {
                    Layout.fillWidth: true
                    Layout.preferredHeight: filesToolbarCol.implicitHeight + 24
                    implicitHeight: filesToolbarCol.implicitHeight + 24
                    color: Theme.background
                    Rectangle {
                        anchors.bottom: parent.bottom
                        width: parent.width
                        height: 1
                        color: Theme.border
                    }

                    // Whisper-thin 2px animated gold sync bar along header bottom while transferring
                    Item {
                        id: headerSyncTrack
                        readonly property bool active: !!Daemon.progress.active || (Daemon.syncHealth.state || "") === "syncing"
                        readonly property double bytesTotal: Number(Daemon.progress.bytes_total || 0)
                        readonly property double bytesDone: Number(Daemon.progress.bytes_done || 0)
                        readonly property bool determinate: bytesTotal > 0 && bytesDone >= 0
                        anchors.left: parent.left
                        anchors.right: parent.right
                        anchors.bottom: parent.bottom
                        height: 2
                        clip: true
                        opacity: active ? 1.0 : 0.0
                        Behavior on opacity { NumberAnimation { duration: 220 } }

                        Rectangle {
                            anchors.fill: parent
                            color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.16)
                        }

                        // Determinate fill when byte counts are known
                        Rectangle {
                            visible: headerSyncTrack.determinate
                            height: parent.height
                            width: Math.max(24, parent.width * Math.min(1.0, headerSyncTrack.bytesDone / Math.max(1, headerSyncTrack.bytesTotal)))
                            color: Theme.accent
                            Behavior on width { NumberAnimation { duration: 180; easing.type: Easing.OutCubic } }
                        }

                        // Indeterminate calm champagne sweep while scanning / negotiating
                        Rectangle {
                            id: sweepBar
                            visible: !headerSyncTrack.determinate && headerSyncTrack.active
                            width: Math.max(80, parent.width * 0.28)
                            height: parent.height
                            radius: 1
                            color: Theme.accent
                            property real progressPos: 0.0
                            x: (parent.width + width) * progressPos - width
                            SequentialAnimation on progressPos {
                                running: sweepBar.visible
                                loops: Animation.Infinite
                                NumberAnimation { from: 0.0; to: 1.0; duration: 1150; easing.type: Easing.InOutSine }
                            }
                        }
                    }

                    ColumnLayout {
                        id: filesToolbarCol
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin
                        anchors.rightMargin: root.pageMargin
                        anchors.topMargin: 12
                        anchors.bottomMargin: 12
                        spacing: 10

                        RowLayout {
                            Layout.fillWidth: true
                            spacing: 10

                            // Back button when inside subfolder
                            ActionBtn {
                                visible: Daemon.currentPath.length > 0
                                subtle: true
                                text: "←"
                                implicitWidth: 32
                                onClicked: Daemon.navigateUp()
                            }

                            // Clickable Breadcrumb Trail (fills remaining space & clips cleanly so buttons never overflow!)
                            Item {
                                Layout.fillWidth: true
                                Layout.minimumWidth: 80
                                implicitHeight: 32
                                clip: true

                                Row {
                                    anchors.verticalCenter: parent.verticalCenter
                                    spacing: 6
                                    Text {
                                        text: "My Files"
                                        color: Daemon.currentPath.length === 0 ? Theme.foreground : Theme.muted
                                        font.pixelSize: 16
                                        font.weight: Font.DemiBold
                                        MouseArea {
                                            anchors.fill: parent
                                            cursorShape: Qt.PointingHandCursor
                                            onClicked: Daemon.browsePath("")
                                        }
                                    }

                                    // Matching 3-state live sync status dot (Green / Pulsing Amber / Muted)
                                    Item {
                                        id: headerStatusDot
                                        visible: Daemon.currentPath.length === 0
                                        width: 18
                                        height: 18
                                        anchors.verticalCenter: parent.verticalCenter
                                        readonly property string healthState: Daemon.syncHealth.state || (Daemon.trustedPeers.length === 0 ? "unpaired" : "offline")
                                        readonly property int syncedCount: Number(Daemon.syncHealth.synced_peers || 0)
                                        readonly property int totalCount: Number(Daemon.syncHealth.total_peers || Daemon.trustedPeers.length)
                                        readonly property bool isSyncing: healthState === "syncing" || !!Daemon.progress.active
                                        readonly property bool isPending: healthState === "pending"
                                        readonly property bool isSynced: healthState === "synced"
                                        readonly property color amberColor: Theme.isDark ? "#E59A38" : "#C87414"

                                        Rectangle {
                                            id: dotCircle
                                            anchors.centerIn: parent
                                            width: 8
                                            height: 8
                                            radius: 4
                                            color: (headerStatusDot.isSyncing || headerStatusDot.isPending)
                                                   ? headerStatusDot.amberColor
                                                   : (headerStatusDot.isSynced
                                                      ? Theme.success
                                                      : Qt.rgba(Theme.muted.r, Theme.muted.g, Theme.muted.b, 0.48))
                                            Behavior on color { ColorAnimation { duration: 240 } }

                                            SequentialAnimation on opacity {
                                                running: headerStatusDot.isSyncing
                                                loops: Animation.Infinite
                                                NumberAnimation { from: 1.0; to: 0.32; duration: 650; easing.type: Easing.InOutSine }
                                                NumberAnimation { from: 0.32; to: 1.0; duration: 650; easing.type: Easing.InOutSine }
                                                onRunningChanged: if (!running) dotCircle.opacity = 1.0
                                            }
                                        }

                                        MouseArea {
                                            id: dotArea
                                            anchors.fill: parent
                                            hoverEnabled: true
                                            cursorShape: Qt.PointingHandCursor
                                            onClicked: {
                                                if (Daemon.trustedPeers.length === 0) {
                                                    root.currentTab = 2;
                                                } else if (!headerStatusDot.isSyncing) {
                                                    Daemon.syncNow();
                                                }
                                            }
                                        }

                                        ToolTip.visible: dotArea.containsMouse
                                        ToolTip.delay: 180
                                        ToolTip.text: headerStatusDot.isSyncing
                                                      ? ("Syncing" + (Daemon.progress.current_file ? (" " + Daemon.progress.current_file) : "")
                                                         + (Number(Daemon.progress.speed_bps || 0) > 0
                                                            ? (" · " + Daemon.formatBytes(Daemon.progress.speed_bps) + "/s")
                                                            : "…"))
                                                      : headerStatusDot.isPending
                                                        ? ("Waiting to sync (" + headerStatusDot.syncedCount + "/" + headerStatusDot.totalCount + " devices up to date) — click to sync")
                                                        : headerStatusDot.isSynced
                                                          ? ("Synced across " + (headerStatusDot.totalCount === 1 ? "paired device" : ("all " + headerStatusDot.totalCount + " devices")))
                                                          : Daemon.trustedPeers.length === 0
                                                            ? "No paired devices yet — open Pairing"
                                                            : "Offline · Click to sync when devices are on Wi-Fi"
                                    }
                                    Repeater {
                                        model: Daemon.currentPath.length > 0 ? Daemon.currentPath.split("/") : []
                                        delegate: Row {
                                            required property int index
                                            required property string modelData
                                            spacing: 6
                                            Text { text: "›"; color: Theme.muted; font.pixelSize: 15 }
                                            Text {
                                                property bool isLast: index === (Daemon.currentPath.split("/").length - 1)
                                                text: modelData
                                                color: isLast ? Theme.foreground : Theme.muted
                                                font.pixelSize: 15
                                                font.weight: isLast ? Font.DemiBold : Font.Normal
                                                MouseArea {
                                                    anchors.fill: parent
                                                    cursorShape: Qt.PointingHandCursor
                                                    onClicked: {
                                                        const parts = Daemon.currentPath.split("/");
                                                        Daemon.browsePath(parts.slice(0, index + 1).join("/"));
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Inline controls on wide windows
                            TextField {
                                visible: !mainStack.stackToolbar
                                Layout.preferredWidth: Math.min(200, Math.max(130, mainStack.width * 0.23))
                                Layout.minimumWidth: 110
                                implicitHeight: 32
                                placeholderText: "Search files..."
                                text: Daemon.searchQuery
                                onTextChanged: Daemon.setSearchQuery(text)
                                color: Theme.foreground
                                placeholderTextColor: Theme.muted
                                font.pixelSize: 13
                                leftPadding: 11
                                rightPadding: 11
                                background: Rectangle {
                                    radius: 8
                                    color: Theme.surface
                                    border.width: 1
                                    border.color: parent.activeFocus ? Theme.accent : Theme.border
                                }
                            }

                            ActionBtn {
                                visible: !mainStack.stackToolbar
                                subtle: true
                                text: "New folder"
                                onClicked: {
                                    root.showNewFolderBar = !root.showNewFolderBar;
                                    if (root.showNewFolderBar) {
                                        inlineFolderName.text = "";
                                        inlineFolderName.forceActiveFocus();
                                    }
                                }
                            }

                            ActionBtn {
                                visible: !mainStack.stackToolbar
                                text: "+ Folder"
                                onClicked: Daemon.pickAndImportFolder()
                            }

                            ActionBtn {
                                visible: !mainStack.stackToolbar
                                text: "+ Files"
                                primary: true
                                onClicked: Daemon.pickAndImportFiles()
                            }
                        }

                        // Compact second row on narrow / tiled windows (wraps cleanly via Flow — zero clipping!)
                        Flow {
                            visible: mainStack.stackToolbar
                            Layout.fillWidth: true
                            spacing: 8

                            TextField {
                                width: Math.max(140, Math.min(220, filesToolbarCol.width - 250))
                                height: 32
                                placeholderText: "Search files..."
                                text: Daemon.searchQuery
                                onTextChanged: Daemon.setSearchQuery(text)
                                color: Theme.foreground
                                placeholderTextColor: Theme.muted
                                font.pixelSize: 13
                                leftPadding: 10
                                rightPadding: 10
                                background: Rectangle {
                                    radius: 8
                                    color: Theme.surface
                                    border.width: 1
                                    border.color: parent.activeFocus ? Theme.accent : Theme.border
                                }
                            }

                            ActionBtn {
                                subtle: true
                                text: "New folder"
                                onClicked: {
                                    root.showNewFolderBar = !root.showNewFolderBar;
                                    if (root.showNewFolderBar) {
                                        inlineFolderName.text = "";
                                        inlineFolderName.forceActiveFocus();
                                    }
                                }
                            }

                            ActionBtn {
                                text: "+ Folder"
                                onClicked: Daemon.pickAndImportFolder()
                            }

                            ActionBtn {
                                text: "+ Files"
                                primary: true
                                onClicked: Daemon.pickAndImportFiles()
                            }
                        }
                    }
                }

                // Crisp inline New Folder bar (zero popup/overlay focus bugs!)
                Rectangle {
                    visible: root.showNewFolderBar
                    Layout.fillWidth: true
                    height: 50
                    color: Theme.surface
                    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border }
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin
                        anchors.rightMargin: root.pageMargin
                        spacing: 10
                        Text { visible: mainStack.width >= 500; text: "New folder:"; color: Theme.muted; font.pixelSize: 13 }
                        TextField {
                            id: inlineFolderName
                            Layout.fillWidth: true
                            Layout.maximumWidth: 280
                            Layout.minimumWidth: 100
                            implicitHeight: 32
                            placeholderText: "Enter folder name..."
                            color: Theme.foreground
                            placeholderTextColor: Theme.muted
                            font.pixelSize: 13
                            leftPadding: 10
                            rightPadding: 10
                            background: Rectangle {
                                radius: 8
                                color: Theme.background
                                border.width: 1
                                border.color: parent.activeFocus ? Theme.accent : Theme.border
                            }
                            Keys.onEscapePressed: root.showNewFolderBar = false
                            onAccepted: {
                                if (text.trim()) {
                                    Daemon.createFolder(text.trim());
                                    text = "";
                                    root.showNewFolderBar = false;
                                }
                            }
                        }
                        ActionBtn {
                            text: "Create"
                            primary: true
                            onClicked: {
                                if (inlineFolderName.text.trim()) {
                                    Daemon.createFolder(inlineFolderName.text.trim());
                                    inlineFolderName.text = "";
                                    root.showNewFolderBar = false;
                                }
                            }
                        }
                        ActionBtn {
                            subtle: true
                            text: "Cancel"
                            onClicked: root.showNewFolderBar = false
                        }
                        Item { Layout.fillWidth: true }
                    }
                }

                // Subtle Column Headers (Proton Drive table aesthetic)
                Rectangle {
                    Layout.fillWidth: true
                    height: 36
                    color: Theme.background
                    Rectangle {
                        anchors.bottom: parent.bottom
                        width: parent.width
                        height: 1
                        color: Theme.border
                        opacity: 0.65
                    }
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin + 4
                        anchors.rightMargin: root.pageMargin + 4
                        Text { text: "Name"; color: Theme.muted; font.pixelSize: 11; font.weight: Font.Medium; Layout.fillWidth: true }
                        Text { visible: !mainStack.hideModifiedCol; text: "Modified"; color: Theme.muted; font.pixelSize: 11; font.weight: Font.Medium; Layout.preferredWidth: 130 }
                        Text { text: "Size"; color: Theme.muted; font.pixelSize: 11; font.weight: Font.Medium; Layout.preferredWidth: mainStack.hideModifiedCol ? 68 : 90 }
                        Item { Layout.preferredWidth: 72 }
                    }
                }

                // File & Folder List (Direct, Clean, Airy)
                ListView {
                    id: fileList
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    model: Daemon.fileEntries
                    ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

                    // Drag-and-drop files or folders straight into Valise!
                    DropArea {
                        id: fileDropArea
                        anchors.fill: parent
                        onDropped: function(drop) {
                            if (drop.hasUrls) {
                                Daemon.importUrls(drop.urls);
                            }
                        }
                        Rectangle {
                            anchors.fill: parent
                            anchors.margins: 14
                            radius: 12
                            visible: fileDropArea.containsDrag
                            color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.10)
                            border.width: 2
                            border.color: Theme.accent
                            Text {
                                anchors.centerIn: parent
                                text: "Drop files or folders to add to Valise"
                                color: Theme.accent
                                font.pixelSize: 15
                                font.weight: Font.DemiBold
                            }
                        }
                    }

                    // Clean Empty State
                    ColumnLayout {
                        visible: fileList.count === 0
                        anchors.centerIn: parent
                        spacing: 10
                        Text {
                            text: Daemon.searchQuery.length > 0 ? "No matching files" : "Your private drive is ready"
                            color: Theme.foreground
                            font.pixelSize: 16
                            font.weight: Font.DemiBold
                            Layout.alignment: Qt.AlignHCenter
                        }
                        Text {
                            text: Daemon.searchQuery.length > 0
                                  ? "Try a different search term."
                                  : "Drag & drop files here, or include files and folders to sync privately."
                            color: Theme.muted
                            font.pixelSize: 13
                            Layout.alignment: Qt.AlignHCenter
                        }
                        RowLayout {
                            visible: Daemon.searchQuery.length === 0
                            Layout.alignment: Qt.AlignHCenter
                            Layout.topMargin: 6
                            spacing: 10
                            ActionBtn { text: "+ Include Folder"; onClicked: Daemon.pickAndImportFolder() }
                            ActionBtn { text: "+ Include Files"; primary: true; onClicked: Daemon.pickAndImportFiles() }
                        }
                    }

                    delegate: Rectangle {
                        id: fileRow
                        required property var modelData
                        readonly property bool rowHovered: rowHover.hovered || (openBtn.visible && openBtn.hovered) || delBtn.hovered
                        readonly property bool itemPending: Daemon.pendingPaths.indexOf(modelData.rel_path) >= 0
                        readonly property bool syncInFlight: !!Daemon.progress.active || (Daemon.syncHealth.state || "") === "syncing"
                        width: fileList.width
                        height: 48
                        color: rowHovered
                               ? Theme.surfaceAlt
                               : (itemPending
                                  ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.065)
                                  : "transparent")
                        Behavior on color { ColorAnimation { duration: 280 } }

                        HoverHandler {
                            id: rowHover
                        }

                        Rectangle {
                            anchors.bottom: parent.bottom
                            anchors.left: parent.left
                            anchors.right: parent.right
                            anchors.leftMargin: 28
                            anchors.rightMargin: 28
                            height: 1
                            color: Theme.border
                            opacity: 0.35
                        }

                        MouseArea {
                            id: rowArea
                            anchors.fill: parent
                            cursorShape: Qt.PointingHandCursor
                            onClicked: {
                                if (modelData.is_dir) Daemon.browsePath(modelData.rel_path);
                                else if (root.isImageExt(modelData.ext)) {
                                    root.previewImageRel = modelData.rel_path;
                                    root.previewImageName = modelData.name;
                                }
                            }
                            onDoubleClicked: {
                                if (modelData.is_dir) Daemon.browsePath(modelData.rel_path);
                                else if (root.isImageExt(modelData.ext)) {
                                    root.previewImageRel = modelData.rel_path;
                                    root.previewImageName = modelData.name;
                                } else {
                                    Daemon.openDriveItem(modelData.rel_path);
                                }
                            }
                        }

                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin + 4
                            anchors.rightMargin: root.pageMargin + 4
                            spacing: 12

                            // Clean Tinted Icon Tile
                            Rectangle {
                                width: 30
                                height: 30
                                radius: 7
                                color: Qt.rgba(
                                    root.fileIconColor(modelData.is_dir, modelData.ext).r,
                                    root.fileIconColor(modelData.is_dir, modelData.ext).g,
                                    root.fileIconColor(modelData.is_dir, modelData.ext).b,
                                    0.14
                                )
                                Text {
                                    anchors.centerIn: parent
                                    text: root.fileIconGlyph(modelData.is_dir, modelData.ext)
                                    color: root.fileIconColor(modelData.is_dir, modelData.ext)
                                    font.pixelSize: 14
                                }
                            }

                            // Name + subtle pending-sync amber indicator (fades away once all peers catch up)
                            RowLayout {
                                Layout.fillWidth: true
                                Layout.minimumWidth: 60
                                spacing: 8
                                Text {
                                    text: modelData.name
                                    color: Theme.foreground
                                    font.pixelSize: 14
                                    font.weight: modelData.is_dir ? Font.Medium : Font.Normal
                                    elide: Text.ElideRight
                                    Layout.fillWidth: true
                                    Layout.minimumWidth: 0
                                    Layout.maximumWidth: implicitWidth
                                }
                                Rectangle {
                                    id: rowPendingDot
                                    visible: fileRow.itemPending
                                    width: 6
                                    height: 6
                                    radius: 3
                                    color: Theme.isDark ? "#E59A38" : "#C87414"
                                    SequentialAnimation on opacity {
                                        running: fileRow.itemPending && fileRow.syncInFlight
                                        loops: Animation.Infinite
                                        NumberAnimation { from: 1.0; to: 0.28; duration: 600; easing.type: Easing.InOutSine }
                                        NumberAnimation { from: 0.28; to: 1.0; duration: 600; easing.type: Easing.InOutSine }
                                        onRunningChanged: if (!running) rowPendingDot.opacity = 1.0
                                    }
                                    MouseArea {
                                        id: rowPendingArea
                                        anchors.fill: parent
                                        anchors.margins: -5
                                        hoverEnabled: true
                                        acceptedButtons: Qt.NoButton
                                    }
                                    ToolTip.visible: rowPendingArea.containsMouse
                                    ToolTip.text: fileRow.syncInFlight ? "Syncing to paired devices…" : "Waiting to sync to paired devices"
                                }
                                Item { Layout.fillWidth: true }
                            }

                            // Modified Date (auto-hides on narrow tiled splits)
                            Text {
                                visible: !mainStack.hideModifiedCol
                                text: Daemon.formatDate(modelData.mtime_ms)
                                color: Theme.muted
                                font.pixelSize: 13
                                Layout.preferredWidth: 130
                            }

                            // Size or Item Count
                            Text {
                                text: modelData.is_dir
                                      ? (modelData.item_count + (modelData.item_count === 1 ? " item" : " items"))
                                      : Daemon.formatBytes(modelData.size)
                                color: Theme.muted
                                font.pixelSize: 13
                                Layout.preferredWidth: mainStack.hideModifiedCol ? 68 : 90
                            }

                            // Hover-only subtle actions (folders open inside Valise on row click; only files show external Open)
                            RowLayout {
                                Layout.preferredWidth: 72
                                spacing: 4
                                opacity: fileRow.rowHovered ? 1.0 : 0.0
                                Behavior on opacity { NumberAnimation { duration: 110 } }

                                Item {
                                    visible: !!modelData.is_dir
                                    implicitWidth: 32
                                    implicitHeight: 32
                                }
                                ActionBtn {
                                    id: openBtn
                                    visible: !modelData.is_dir
                                    subtle: true
                                    text: "↗"
                                    implicitWidth: 32
                                    ToolTip.visible: hovered
                                    ToolTip.text: "Open externally"
                                    onClicked: Daemon.openDriveItem(modelData.rel_path)
                                }
                                ActionBtn {
                                    id: delBtn
                                    subtle: true
                                    danger: true
                                    text: "×"
                                    implicitWidth: 32
                                    ToolTip.visible: hovered
                                    ToolTip.text: "Move to Trash"
                                    onClicked: {
                                        root.pendingDeletePath = modelData.rel_path;
                                        root.pendingDeleteName = modelData.name;
                                        root.pendingDeleteIsDir = !!modelData.is_dir;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // =================================================================
            // TAB 1: SYNC (CALM STATUS HUB + PROGRESS + CONFLICTS/TRASH ONLY WHEN NEEDED)
            // =================================================================
            ScrollView {
                id: syncScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: syncScroll.availableWidth
                    spacing: 16

                    // Header
                    Rectangle {
                        Layout.fillWidth: true
                        height: 60
                        color: Theme.background
                        Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border }
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin
                            anchors.rightMargin: root.pageMargin
                            spacing: 8
                            Text { text: "Sync"; color: Theme.foreground; font.pixelSize: 16; font.weight: Font.DemiBold }
                            Item { Layout.fillWidth: true }
                            ActionBtn { text: mainStack.width < 520 ? "Folder" : "Open Drive Folder"; onClicked: Daemon.openLocalPath(Daemon.vaultRoot) }
                            ActionBtn { text: "Sync Now"; primary: true; onClicked: Daemon.syncNow() }
                        }
                    }

                    // Main Sync Status Card
                    CleanCard {
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: syncCol.implicitHeight + 36
                        implicitHeight: syncCol.implicitHeight + 36
                        ColumnLayout {
                            id: syncCol
                            anchors.fill: parent
                            anchors.margins: 18
                            spacing: 10
                            RowLayout {
                                spacing: 10
                                Rectangle {
                                    width: 10
                                    height: 10
                                    radius: 5
                                    color: Daemon.progress.active ? Theme.accent : (Daemon.connected ? Theme.success : Theme.danger)
                                }
                                Text {
                                    text: Daemon.progress.active
                                          ? ((Daemon.progress.phase === "pushing" ? "Sending " : "Downloading ") + (Daemon.progress.current_file || "files"))
                                          : (Daemon.trustedPeers.length > 0 ? "Up to date" : "Ready — pair a device to begin syncing")
                                    color: Theme.foreground
                                    font.pixelSize: 15
                                    font.weight: Font.DemiBold
                                    Layout.fillWidth: true
                                }
                                Text {
                                    visible: !!Daemon.progress.active
                                    text: Daemon.formatBytes(Daemon.progress.speed_bps || 0) + "/s"
                                    color: Theme.accent
                                    font.family: "monospace"
                                    font.pixelSize: 12
                                }
                            }
                            Rectangle {
                                visible: !!Daemon.progress.active
                                Layout.fillWidth: true
                                height: 5
                                radius: 3
                                color: Theme.background
                                Rectangle {
                                    height: parent.height
                                    radius: 3
                                    color: Theme.accent
                                    width: Daemon.progress.bytes_total > 0
                                           ? parent.width * Math.min(1.0, (Daemon.progress.bytes_done || 0) / Daemon.progress.bytes_total)
                                           : parent.width * 0.4
                                }
                            }
                            Text {
                                text: root.totalVaultFiles() + " files (" + Daemon.formatBytes(root.totalVaultBytes()) + ")  •  "
                                      + Daemon.trustedPeers.length + " paired " + (Daemon.trustedPeers.length === 1 ? "device" : "devices")
                                      + "  •  Local folder: " + Daemon.vaultRoot
                                color: Theme.muted
                                font.pixelSize: 13
                                elide: Text.ElideMiddle
                                Layout.fillWidth: true
                            }
                        }
                    }

                    // Appearance Mode Card (System / OLED Dark / Washi Light — stacks cleanly when narrow!)
                    CleanCard {
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: appGrid.implicitHeight + 32
                        implicitHeight: appGrid.implicitHeight + 32
                        GridLayout {
                            id: appGrid
                            anchors.fill: parent
                            anchors.margins: 16
                            columns: mainStack.width < 580 ? 1 : 2
                            columnSpacing: 16
                            rowSpacing: 12
                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: 2
                                Text { text: "Appearance"; color: Theme.foreground; font.pixelSize: 14; font.weight: Font.DemiBold }
                                Text {
                                    text: "Follow Omarchy system theme, or switch between OLED Dark and Washi Light."
                                    color: Theme.muted
                                    font.pixelSize: 12
                                    wrapMode: Text.Wrap
                                    Layout.fillWidth: true
                                }
                            }
                            Rectangle {
                                radius: 10
                                color: Theme.background
                                border.width: 1
                                border.color: Theme.border
                                implicitWidth: themeSeg.implicitWidth + 8
                                implicitHeight: 36
                                RowLayout {
                                    id: themeSeg
                                    anchors.centerIn: parent
                                    spacing: 4
                                    Repeater {
                                        model: [
                                            { key: "system", label: "System" },
                                            { key: "dark", label: "Dark" },
                                            { key: "light", label: "Light" }
                                        ]
                                        delegate: Rectangle {
                                            required property var modelData
                                            property bool active: Theme.themeMode === modelData.key
                                            radius: 7
                                            color: active ? Theme.accent : "transparent"
                                            implicitWidth: 68
                                            implicitHeight: 28
                                            Text {
                                                anchors.centerIn: parent
                                                text: modelData.label
                                                color: active ? Theme.onAccent : Theme.muted
                                                font.pixelSize: 12
                                                font.weight: active ? Font.DemiBold : Font.Medium
                                            }
                                            MouseArea {
                                                anchors.fill: parent
                                                cursorShape: Qt.PointingHandCursor
                                                onClicked: Theme.setThemeMode(modelData.key)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Conflicts Card (Only shown when conflicts exist!)
                    CleanCard {
                        visible: Daemon.conflicts.length > 0
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        border.color: Theme.warning
                        Layout.preferredHeight: cCol.implicitHeight + 32
                        implicitHeight: cCol.implicitHeight + 32
                        ColumnLayout {
                            id: cCol
                            anchors.fill: parent
                            anchors.margins: 16
                            spacing: 10
                            Text { text: "Needs Attention (" + Daemon.conflicts.length + " conflict)"; color: Theme.warning; font.pixelSize: 14; font.weight: Font.DemiBold }
                            Repeater {
                                model: Daemon.conflicts
                                delegate: RowLayout {
                                    required property var modelData
                                    Layout.fillWidth: true
                                    spacing: 10
                                    ColumnLayout {
                                        Layout.fillWidth: true
                                        spacing: 2
                                        Text { text: modelData.canonical_rel_path; color: Theme.foreground; font.pixelSize: 13 }
                                        Text { text: modelData.conflict_rel_path; color: Theme.muted; font.pixelSize: 11 }
                                    }
                                    ActionBtn { text: "Keep Main"; onClicked: Daemon.resolveConflict(modelData.folder_id, modelData.conflict_rel_path, "keep_canonical") }
                                    ActionBtn { text: "Keep Copy"; positive: true; onClicked: Daemon.resolveConflict(modelData.folder_id, modelData.conflict_rel_path, "keep_conflict") }
                                }
                            }
                        }
                    }

                    // Recently Deleted Trash Card (Only shown when trash has items!)
                    CleanCard {
                        visible: Daemon.trash.length > 0
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: tCol.implicitHeight + 32
                        implicitHeight: tCol.implicitHeight + 32
                        ColumnLayout {
                            id: tCol
                            anchors.fill: parent
                            anchors.margins: 16
                            spacing: 8
                            Text { text: "Recently Deleted (" + Daemon.trash.length + ")"; color: Theme.foreground; font.pixelSize: 14; font.weight: Font.DemiBold }
                            Repeater {
                                model: Daemon.trash.slice(0, 8)
                                delegate: RowLayout {
                                    required property var modelData
                                    Layout.fillWidth: true
                                    Text { text: modelData.original_rel_path; color: Theme.foreground; font.pixelSize: 13; elide: Text.ElideMiddle; Layout.fillWidth: true }
                                    Text { text: Daemon.formatBytes(modelData.size); color: Theme.muted; font.pixelSize: 12 }
                                    ActionBtn { text: "Restore"; onClicked: Daemon.restoreTrash(modelData.folder_id, modelData.trash_id) }
                                }
                            }
                        }
                    }

                    // Quiet Recent Activity
                    CleanCard {
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: evCol.implicitHeight + 32
                        implicitHeight: evCol.implicitHeight + 32
                        ColumnLayout {
                            id: evCol
                            anchors.fill: parent
                            anchors.margins: 16
                            spacing: 8
                            Text { text: "Recent Activity"; color: Theme.foreground; font.pixelSize: 14; font.weight: Font.DemiBold }
                            Text { visible: Daemon.events.length === 0; text: "No sync activity yet."; color: Theme.muted; font.pixelSize: 13 }
                            Repeater {
                                model: Daemon.events.slice(0, 12)
                                delegate: Text {
                                    required property var modelData
                                    text: modelData.message || ""
                                    color: Theme.muted
                                    font.pixelSize: 13
                                    elide: Text.ElideRight
                                    Layout.fillWidth: true
                                }
                            }
                        }
                    }

                    // About Studio Card
                    CleanCard {
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: aboutCol.implicitHeight + 36
                        implicitHeight: aboutCol.implicitHeight + 36
                        ColumnLayout {
                            id: aboutCol
                            anchors.fill: parent
                            anchors.margins: 18
                            spacing: 12

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 12
                                Rectangle {
                                    width: 44; height: 44; radius: 11
                                    color: Theme.background
                                    border.width: 1
                                    border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.42)
                                    Image {
                                        anchors.centerIn: parent
                                        source: "qrc:/qt/qml/Valise/qml/valise-logo.svg"
                                        sourceSize: Qt.size(28, 28)
                                        width: 26; height: 26
                                        smooth: true
                                    }
                                }
                                ColumnLayout {
                                    Layout.fillWidth: true
                                    spacing: 2
                                    RowLayout {
                                        spacing: 8
                                        Text { text: "Valise"; color: Theme.foreground; font.pixelSize: 16; font.weight: Font.DemiBold }
                                        Rectangle {
                                            radius: 6
                                            color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                                            border.width: 1
                                            border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.38)
                                            implicitWidth: verTxt.implicitWidth + 14
                                            implicitHeight: 20
                                            Text {
                                                id: verTxt
                                                anchors.centerIn: parent
                                                text: "v" + Daemon.appVersion
                                                color: Theme.accent
                                                font.family: "monospace"
                                                font.pixelSize: 11
                                                font.weight: Font.DemiBold
                                            }
                                        }
                                    }
                                    Text { text: "Your private pocket vault"; color: Theme.muted; font.pixelSize: 12 }
                                }
                            }

                            Text {
                                Layout.fillWidth: true
                                wrapMode: Text.WordWrap
                                text: "Local-first encrypted file sync across your computer, server, and phone — strictly over home Wi-Fi or direct Wi-Fi Direct, with zero cloud relays."
                                color: Theme.muted
                                font.pixelSize: 13
                            }

                            Rectangle { Layout.fillWidth: true; height: 1; color: Theme.border }

                            RowLayout {
                                Layout.fillWidth: true
                                Text { text: "Developed by"; color: Theme.muted; font.pixelSize: 12 }
                                Item { Layout.fillWidth: true }
                                Text {
                                    text: "z1d0v"
                                    color: Theme.accent
                                    font.pixelSize: 13
                                    font.weight: Font.DemiBold
                                    MouseArea {
                                        anchors.fill: parent
                                        cursorShape: Qt.PointingHandCursor
                                        onClicked: Qt.openUrlExternally("https://github.com/z1d0v/valise")
                                    }
                                }
                            }
                            RowLayout {
                                Layout.fillWidth: true
                                Text { text: "Privacy"; color: Theme.muted; font.pixelSize: 12 }
                                Item { Layout.fillWidth: true }
                                Text { text: "100% local · Zero cloud or tracking"; color: Theme.foreground; font.family: "monospace"; font.pixelSize: 11 }
                            }
                            RowLayout {
                                Layout.fillWidth: true
                                Text { text: "Encryption"; color: Theme.muted; font.pixelSize: 12 }
                                Item { Layout.fillWidth: true }
                                Text { text: "Noise v2 · ECDSA P-256 · AES-256-GCM"; color: Theme.foreground; font.family: "monospace"; font.pixelSize: 11 }
                            }
                            RowLayout {
                                Layout.fillWidth: true
                                Text { text: "License"; color: Theme.muted; font.pixelSize: 12 }
                                Item { Layout.fillWidth: true }
                                Text { text: "MIT"; color: Theme.foreground; font.family: "monospace"; font.pixelSize: 11 }
                            }
                        }
                    }

                    Item { height: 24 }
                }
            }

            // =================================================================
            // TAB 2: PAIRING (UNIFIED HOME WI-FI + DIRECT CONNECT — ZERO HASSLE)
            // =================================================================
            ScrollView {
                id: pairingScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: pairingScroll.availableWidth
                    spacing: 16

                    // Header
                    Rectangle {
                        Layout.fillWidth: true
                        height: 60
                        color: Theme.background
                        Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border }
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin
                            anchors.rightMargin: root.pageMargin
                            Text { text: "Pairing"; color: Theme.foreground; font.pixelSize: 16; font.weight: Font.DemiBold }
                            Item { Layout.fillWidth: true }
                            Text {
                                text: Daemon.localIps.length ? Daemon.localIps[0] : ""
                                color: Theme.muted
                                font.family: "monospace"
                                font.pixelSize: 11
                                elide: Text.ElideRight
                            }
                        }
                    }

                    // 1-Tap Incoming Pairing Approval Banner (appears automatically — urgent top banner)
                    Repeater {
                        model: Daemon.pendingPairs
                        delegate: CleanCard {
                            required property var modelData
                            Layout.fillWidth: true
                            Layout.leftMargin: root.pageMargin
                            Layout.rightMargin: root.pageMargin
                            border.color: Theme.accent
                            Layout.preferredHeight: 74
                            implicitHeight: 74
                            RowLayout {
                                anchors.fill: parent
                                anchors.margins: 16
                                spacing: 14
                                ColumnLayout {
                                    Layout.fillWidth: true
                                    spacing: 2
                                    Text { text: "Allow " + modelData.device_name + " to connect?"; color: Theme.foreground; font.pixelSize: 14; font.weight: Font.DemiBold; elide: Text.ElideRight; Layout.fillWidth: true }
                                    Text { text: "Match code: " + modelData.sas_code; color: Theme.accent; font.family: "monospace"; font.pixelSize: 13; font.weight: Font.Bold }
                                }
                                ActionBtn { text: "Decline"; onClicked: Daemon.rejectPair(modelData.device_id) }
                                ActionBtn { text: "Allow"; positive: true; onClicked: Daemon.approvePair(modelData.device_id) }
                            }
                        }
                    }

                    // HERO CARD: Paired Devices (elevated, champagne-gold highlight at top of Pairing)
                    Rectangle {
                        visible: Daemon.trustedPeers.length > 0
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: tpCol.implicitHeight + 38
                        implicitHeight: tpCol.implicitHeight + 38
                        radius: 13
                        color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.08)
                        border.width: 1
                        border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.45)

                        ColumnLayout {
                            id: tpCol
                            anchors.fill: parent
                            anchors.margins: 19
                            spacing: 12

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 10
                                Text {
                                    text: "Paired Devices"
                                    color: Theme.foreground
                                    font.pixelSize: 15
                                    font.weight: Font.DemiBold
                                }
                                Rectangle {
                                    radius: 10
                                    color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.18)
                                    border.width: 1
                                    border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.40)
                                    implicitWidth: countLbl.implicitWidth + 14
                                    implicitHeight: 21
                                    Text {
                                        id: countLbl
                                        anchors.centerIn: parent
                                        text: Daemon.trustedPeers.length + " paired"
                                        color: Theme.accent
                                        font.pixelSize: 11
                                        font.weight: Font.DemiBold
                                    }
                                }
                                Item { Layout.fillWidth: true }
                                Text {
                                    visible: mainStack.width >= 500
                                    text: "Encrypted • Noise v2"
                                    color: Theme.muted
                                    font.pixelSize: 11
                                }
                            }

                            Repeater {
                                model: Daemon.trustedPeers
                                delegate: Rectangle {
                                    required property var modelData
                                    property var livePeer: root.findDiscovered(modelData.device_id)
                                    Layout.fillWidth: true
                                    Layout.preferredHeight: 58
                                    implicitHeight: 58
                                    radius: 10
                                    color: Theme.surface
                                    border.width: 1
                                    border.color: livePeer ? Qt.rgba(Theme.success.r, Theme.success.g, Theme.success.b, 0.45) : Theme.border

                                    RowLayout {
                                        anchors.fill: parent
                                        anchors.leftMargin: 14
                                        anchors.rightMargin: 14
                                        spacing: 10

                                        Rectangle {
                                            width: 34
                                            height: 34
                                            radius: 9
                                            color: livePeer
                                                   ? Qt.rgba(Theme.success.r, Theme.success.g, Theme.success.b, 0.14)
                                                   : Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                                            Rectangle {
                                                anchors.centerIn: parent
                                                width: 10
                                                height: 10
                                                radius: 5
                                                color: livePeer ? Theme.success : Theme.accent
                                            }
                                        }

                                        ColumnLayout {
                                            Layout.fillWidth: true
                                            Layout.minimumWidth: 60
                                            spacing: 2
                                            RowLayout {
                                                Layout.fillWidth: true
                                                spacing: 8
                                                Text {
                                                    text: modelData.device_name
                                                    color: Theme.foreground
                                                    font.pixelSize: 14
                                                    font.weight: Font.DemiBold
                                                    elide: Text.ElideRight
                                                    Layout.fillWidth: true
                                                    Layout.minimumWidth: 0
                                                    Layout.maximumWidth: implicitWidth
                                                }
                                                Rectangle {
                                                    visible: !!livePeer
                                                    radius: 6
                                                    color: Qt.rgba(Theme.success.r, Theme.success.g, Theme.success.b, 0.16)
                                                    implicitWidth: onLbl.implicitWidth + 10
                                                    implicitHeight: 18
                                                    Text {
                                                        id: onLbl
                                                        anchors.centerIn: parent
                                                        text: "Online"
                                                        color: Theme.success
                                                        font.pixelSize: 10
                                                        font.weight: Font.DemiBold
                                                    }
                                                }
                                                Item { Layout.fillWidth: true }
                                            }
                                            Text {
                                                text: livePeer
                                                      ? (livePeer.via_wifi_direct ? "Direct connection • " : "Home Wi-Fi • ") + livePeer.ip
                                                      : (modelData.last_addr ? "Last seen at " + modelData.last_addr.split(":")[0] : "Paired • Ready to sync")
                                                color: Theme.muted
                                                font.pixelSize: 11
                                                elide: Text.ElideRight
                                                Layout.fillWidth: true
                                            }
                                        }

                                        ActionBtn {
                                            text: "Sync"
                                            primary: true
                                            onClicked: {
                                                if (livePeer) Daemon.syncAddr(livePeer.ip + ":" + livePeer.port);
                                                else if (modelData.last_addr) Daemon.syncAddr(modelData.last_addr);
                                                else Daemon.syncNow();
                                            }
                                        }
                                        ActionBtn {
                                            subtle: true
                                            danger: true
                                            text: mainStack.width < 480 ? "×" : "Remove"
                                            onClicked: Daemon.removePeer(modelData.device_id)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Discoverable on Wi-Fi Card (Fixed title = ON state; Off = Stealth)
                    CleanCard {
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        border.color: Daemon.discoverable ? Theme.accent : Theme.border
                        Layout.preferredHeight: discGrid.implicitHeight + 36
                        implicitHeight: discGrid.implicitHeight + 36
                        GridLayout {
                            id: discGrid
                            anchors.fill: parent
                            anchors.margins: 18
                            columns: mainStack.width < 520 ? 1 : 2
                            columnSpacing: 16
                            rowSpacing: 12
                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: 4
                                RowLayout {
                                    spacing: 8
                                    Rectangle {
                                        width: 8
                                        height: 8
                                        radius: 4
                                        color: Daemon.discoverable ? Theme.accent : Theme.muted
                                    }
                                    Text {
                                        text: "Discoverable on Wi-Fi"
                                        color: Theme.foreground
                                        font.pixelSize: 14
                                        font.weight: Font.DemiBold
                                    }
                                    Text {
                                        visible: Daemon.discoverable && Daemon.discoverableExpiresIn > 0
                                        text: {
                                            const m = Math.floor(Daemon.discoverableExpiresIn / 60);
                                            const s = Daemon.discoverableExpiresIn % 60;
                                            return m + ":" + (s < 10 ? "0" + s : s);
                                        }
                                        color: Theme.accent
                                        font.family: "monospace"
                                        font.pixelSize: 12
                                    }
                                    Text {
                                        visible: !Daemon.discoverable
                                        text: "Hidden"
                                        color: Theme.muted
                                        font.pixelSize: 12
                                    }
                                }
                                Text {
                                    text: Daemon.discoverable
                                          ? "Visible on this Wi-Fi so your phone or server can find and pair with this computer."
                                          : "Off (Stealth) — hidden on Wi-Fi. Turn on briefly to pair a new device."
                                    color: Theme.muted
                                    font.pixelSize: 12
                                    wrapMode: Text.Wrap
                                    Layout.fillWidth: true
                                }
                            }
                            ActionBtn {
                                text: Daemon.discoverable ? "Turn Off" : "Turn On"
                                primary: !Daemon.discoverable
                                onClicked: Daemon.setDiscoverable(!Daemon.discoverable)
                            }
                        }
                    }

                    // Nearby on Home Wi-Fi (Unpaired devices ready to pair)
                    CleanCard {
                        id: nearbyCard
                        property var nearbyNew: root.unpairedDiscoveredPeers()
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: nearCol.implicitHeight + 36
                        implicitHeight: nearCol.implicitHeight + 36
                        ColumnLayout {
                            id: nearCol
                            anchors.fill: parent
                            anchors.margins: 18
                            spacing: 12
                            Text { text: "Nearby on Wi-Fi"; color: Theme.foreground; font.pixelSize: 14; font.weight: Font.DemiBold }
                            Text {
                                visible: nearbyCard.nearbyNew.length === 0
                                text: "Looking for new devices on this Wi-Fi network..."
                                color: Theme.muted
                                font.pixelSize: 13
                                wrapMode: Text.Wrap
                                Layout.fillWidth: true
                            }
                            Repeater {
                                model: nearbyCard.nearbyNew
                                delegate: RowLayout {
                                    required property var modelData
                                    Layout.fillWidth: true
                                    spacing: 12
                                    Rectangle {
                                        width: 8
                                        height: 8
                                        radius: 4
                                        color: Theme.success
                                    }
                                    ColumnLayout {
                                        Layout.fillWidth: true
                                        spacing: 1
                                        Text { text: modelData.device_name; color: Theme.foreground; font.pixelSize: 14; font.weight: Font.Medium; elide: Text.ElideRight; Layout.fillWidth: true }
                                        Text { text: modelData.via_wifi_direct ? "Direct connection" : "Home Wi-Fi"; color: Theme.muted; font.pixelSize: 11 }
                                    }
                                    ActionBtn {
                                        text: "Pair"
                                        primary: true
                                        onClicked: Daemon.pairAddr(modelData.ip + ":" + modelData.port)
                                    }
                                }
                            }
                        }
                    }

                    // Consolidated Direct Connect (Wi-Fi Direct away from home — QR stacks cleanly on narrow windows)
                    CleanCard {
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin
                        Layout.rightMargin: root.pageMargin
                        Layout.preferredHeight: dcGrid.implicitHeight + 36
                        implicitHeight: dcGrid.implicitHeight + 36
                        GridLayout {
                            id: dcGrid
                            anchors.fill: parent
                            anchors.margins: 18
                            columns: mainStack.width < 560 ? 1 : 2
                            columnSpacing: 20
                            rowSpacing: 14

                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: 8
                                Text { text: "Direct Connect (Away from Home)"; color: Theme.foreground; font.pixelSize: 14; font.weight: Font.DemiBold }
                                Text {
                                    text: Daemon.wifiDirect.active
                                          ? "Scan the QR code with your phone's camera to connect directly — no router needed."
                                          : "Sync directly with your phone when you don't have a shared Wi-Fi network."
                                    color: Theme.muted
                                    font.pixelSize: 13
                                    wrapMode: Text.Wrap
                                    Layout.fillWidth: true
                                }
                                Text {
                                    visible: !!(Daemon.wifiDirect.active && Daemon.wifiDirect.ssid)
                                    text: (Daemon.wifiDirect.ssid || "") + "   •   " + (Daemon.wifiDirect.passphrase || "")
                                    color: Theme.accent
                                    font.family: "monospace"
                                    font.pixelSize: 12
                                    wrapMode: Text.WrapAnywhere
                                    Layout.fillWidth: true
                                }
                                RowLayout {
                                    Layout.topMargin: 4
                                    ActionBtn {
                                        text: Daemon.wifiDirect.active ? "Turn Off" : "Start Direct Connect"
                                        primary: !Daemon.wifiDirect.active
                                        danger: !!Daemon.wifiDirect.active
                                        onClicked: {
                                            if (Daemon.wifiDirect.active) Daemon.stopWifiDirect();
                                            else Daemon.startWifiDirect();
                                        }
                                    }
                                }
                            }

                            Rectangle {
                                visible: !!(Daemon.wifiDirect.active && Daemon.wifiDirect.wifi_qr_payload)
                                width: 154
                                height: 154
                                Layout.preferredWidth: 154
                                Layout.preferredHeight: 154
                                radius: 10
                                color: "#ffffff"
                                QrCode {
                                    anchors.fill: parent
                                    anchors.margins: 7
                                    payload: Daemon.wifiDirect.wifi_qr_payload || ""
                                }
                            }
                        }
                    }

                    // Subtle optional manual IP fallback (wraps cleanly on narrow splits)
                    Flow {
                        Layout.fillWidth: true
                        Layout.leftMargin: root.pageMargin + 2
                        Layout.rightMargin: root.pageMargin
                        spacing: 8
                        ActionBtn {
                            subtle: true
                            text: root.showManualIp ? "Hide manual address" : "Connect by IP address..."
                            onClicked: root.showManualIp = !root.showManualIp
                        }
                        TextField {
                            id: manualIpField
                            visible: root.showManualIp
                            width: 200
                            height: 32
                            placeholderText: "192.168.1.50"
                            color: Theme.foreground
                            placeholderTextColor: Theme.muted
                            font.pixelSize: 13
                            background: Rectangle {
                                radius: 8
                                color: Theme.surface
                                border.width: 1
                                border.color: Theme.border
                            }
                        }
                        ActionBtn {
                            visible: root.showManualIp
                            text: "Pair"
                            primary: true
                            onClicked: {
                                let v = manualIpField.text.trim();
                                if (v) {
                                    if (v.indexOf(":") < 0) v = v + ":47747";
                                    Daemon.pairAddr(v);
                                    manualIpField.text = "";
                                }
                            }
                        }
                    }

                    Item { height: 24 }
                }
            }
        }
    }

    // In-App Obsidian Image Lightbox (click image in Files -> stays inside Valise!)
    Rectangle {
        id: imageLightbox
        visible: root.previewImageRel.length > 0
        anchors.fill: parent
        color: Qt.rgba(0.03, 0.03, 0.04, 0.96)
        focus: visible
        z: 50
        Keys.onEscapePressed: root.previewImageRel = ""

        MouseArea {
            anchors.fill: parent
            onClicked: root.previewImageRel = ""
        }

        ColumnLayout {
            anchors.fill: parent
            anchors.margins: 22
            spacing: 14

            RowLayout {
                Layout.fillWidth: true
                spacing: 12
                ActionBtn {
                    text: "← Back"
                    onClicked: root.previewImageRel = ""
                }
                Text {
                    text: root.previewImageName
                    color: Theme.foreground
                    font.pixelSize: 15
                    font.weight: Font.Medium
                    elide: Text.ElideMiddle
                    Layout.fillWidth: true
                }
                ActionBtn {
                    text: "Open externally"
                    onClicked: Daemon.openDriveItem(root.previewImageRel)
                }
            }

            Item {
                Layout.fillWidth: true
                Layout.fillHeight: true
                Image {
                    anchors.fill: parent
                    source: Daemon.driveItemUrl(root.previewImageRel)
                    fillMode: Image.PreserveAspectFit
                    asynchronous: true
                    smooth: true
                    cache: false
                }
            }
        }
    }

    // Delete Confirmation Overlay (in-window modal — crisp focus, Esc/Enter support)
    Rectangle {
        id: deleteConfirmOverlay
        visible: root.pendingDeletePath.length > 0
        anchors.fill: parent
        color: Qt.rgba(0, 0, 0, 0.62)
        focus: visible
        z: 60
        Keys.onEscapePressed: root.pendingDeletePath = ""
        Keys.onReturnPressed: {
            const p = root.pendingDeletePath;
            root.pendingDeletePath = "";
            if (p.length > 0) Daemon.deleteFile(p);
        }
        Keys.onEnterPressed: {
            const p = root.pendingDeletePath;
            root.pendingDeletePath = "";
            if (p.length > 0) Daemon.deleteFile(p);
        }

        MouseArea {
            anchors.fill: parent
            onClicked: root.pendingDeletePath = ""
        }

        CleanCard {
            anchors.centerIn: parent
            width: Math.min(420, root.width - 64)
            implicitHeight: delDialogCol.implicitHeight + 40
            border.color: Qt.rgba(Theme.danger.r, Theme.danger.g, Theme.danger.b, 0.45)

            // Absorb clicks inside the dialog card so they don't hit the backdrop MouseArea
            MouseArea {
                anchors.fill: parent
                onClicked: {}
            }

            ColumnLayout {
                id: delDialogCol
                anchors.fill: parent
                anchors.margins: 20
                spacing: 14

                Text {
                    text: root.pendingDeleteIsDir ? "Delete folder?" : "Delete file?"
                    color: Theme.foreground
                    font.pixelSize: 16
                    font.weight: Font.DemiBold
                }

                Rectangle {
                    Layout.fillWidth: true
                    implicitHeight: delItemCol.implicitHeight + 16
                    radius: 8
                    color: Theme.surfaceAlt
                    border.width: 1
                    border.color: Theme.border
                    ColumnLayout {
                        id: delItemCol
                        anchors.fill: parent
                        anchors.margins: 8
                        spacing: 2
                        Text {
                            text: root.pendingDeleteName
                            color: Theme.foreground
                            font.pixelSize: 13
                            font.weight: Font.Medium
                            elide: Text.ElideMiddle
                            Layout.fillWidth: true
                        }
                        Text {
                            visible: root.pendingDeletePath !== root.pendingDeleteName
                            text: root.pendingDeletePath
                            color: Theme.muted
                            font.pixelSize: 11
                            elide: Text.ElideMiddle
                            Layout.fillWidth: true
                        }
                    }
                }

                Text {
                    text: root.pendingDeleteIsDir
                          ? "This will remove the folder and move any files inside to Trash across your synced devices."
                          : "This will move the file to Trash across your synced devices. You can restore it from Sync → Recently Deleted."
                    color: Theme.muted
                    font.pixelSize: 12
                    wrapMode: Text.Wrap
                    Layout.fillWidth: true
                }

                RowLayout {
                    Layout.fillWidth: true
                    Layout.topMargin: 4
                    spacing: 10
                    Item { Layout.fillWidth: true }
                    ActionBtn {
                        text: "Cancel"
                        onClicked: root.pendingDeletePath = ""
                    }
                    ActionBtn {
                        text: "Move to Trash"
                        dangerSolid: true
                        onClicked: {
                            const p = root.pendingDeletePath;
                            root.pendingDeletePath = "";
                            Daemon.deleteFile(p);
                        }
                    }
                }
            }
        }
    }

    // Quiet Toast Pill
    Rectangle {
        visible: Daemon.toastMessage.length > 0
        anchors.bottom: parent.bottom
        anchors.horizontalCenter: parent.horizontalCenter
        anchors.bottomMargin: 22
        radius: 10
        color: Theme.surfaceAlt
        border.width: 1
        border.color: Theme.border
        implicitWidth: toastLbl.implicitWidth + 28
        implicitHeight: 38
        Text {
            id: toastLbl
            anchors.centerIn: parent
            text: Daemon.toastMessage
            color: Theme.foreground
            font.pixelSize: 13
        }
    }
}
