import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Shapes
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
    readonly property color amberColor: Theme.isDark ? "#E59A38" : "#C87414"
    readonly property bool anyModalOpen: showSettingsModal
                                         || showFolderPicker
                                         || previewImageRel.length > 0
                                         || pendingDeleteItems.length > 0
                                         || renamingRelPath.length > 0
                                         || movingItems.length > 0
                                         || confirmEmptyTrash
    readonly property bool typingInField: activeFocusItem instanceof TextInput

    // 0 = Files, 1 = Pairing, 2 = Trash (Settings lives in the sleek modal drawer!)
    property int currentTab: 0
    property bool showSettingsModal: false
    property bool showManualIp: false
    property bool showNewFolderBar: false
    property string sortField: "name" // "name" | "modified" | "size"
    property bool sortAsc: true

    // Multi-select & keyboard focus state (Files view)
    property var selectedPaths: []
    property int focusedIndex: -1
    property int selectionAnchorIndex: -1
    property string lastSelectionDir: ""
    property string lastSelectionQuery: ""
    readonly property bool hasSelection: root.selectedPaths.length > 0
    readonly property bool allSelected: root.sortedFileEntries.length > 0
                                        && root.selectedPaths.length === root.sortedFileEntries.length
    readonly property double selectedTotalBytes: {
        const sel = root.selectedPaths || [];
        if (sel.length === 0) return 0;
        const list = root.sortedFileEntries || [];
        let sum = 0;
        for (let i = 0; i < list.length; i++) {
            if (sel.indexOf(list[i].rel_path) >= 0) {
                sum += Number(list[i].size || 0);
            }
        }
        return sum;
    }

    property string previewImageRel: ""
    property string previewImageName: ""
    property var pendingDeleteItems: []
    property string renamingRelPath: ""
    property string renamingOriginalName: ""
    property bool renamingIsDir: false
    property var movingItems: []
    property bool confirmEmptyTrash: false

    // Native theme-matched Folder Picker modal state (100% unambiguous subfolder selection!)
    property bool showFolderPicker: false
    property string pickerDir: ""
    property string pickerSelectedPath: ""
    property string pickerFilter: ""
    property bool pickerShowHidden: false
    property var pickerPlaces: []
    property var pickerSubdirs: []
    readonly property string pickerTargetPath: root.pickerSelectedPath.length > 0 ? root.pickerSelectedPath : root.pickerDir

    function prettyLocalPath(p) {
        if (!p) return "";
        const home = Daemon.homePath();
        if (home && p === home) return "~";
        if (home && p.indexOf(home + "/") === 0) return "~" + p.slice(home.length);
        return p;
    }

    function navigatePicker(dirPath) {
        if (!dirPath) return;
        root.pickerDir = dirPath;
        root.pickerSelectedPath = "";
        root.pickerFilter = "";
        root.pickerSubdirs = Daemon.listLocalSubdirs(dirPath, root.pickerShowHidden);
    }

    function openFolderPicker() {
        root.pickerPlaces = Daemon.listLocalPlaces();
        const startDir = root.pickerDir.length > 0 ? root.pickerDir : Daemon.homePath();
        root.navigatePicker(startDir);
        root.showFolderPicker = true;
    }

    readonly property var filteredPickerSubdirs: {
        const list = root.pickerSubdirs || [];
        const q = root.pickerFilter.trim().toLowerCase();
        if (!q) return list;
        let out = [];
        for (let i = 0; i < list.length; i++) {
            if (String(list[i].name || "").toLowerCase().indexOf(q) >= 0) out.push(list[i]);
        }
        return out;
    }

    function activityVerb(phase) {
        if (phase === "importing") return "Copying";
        if (phase === "indexing") return "Indexing";
        if (phase === "pulling") return "Receiving";
        if (phase === "pushing") return "Sending";
        return "Syncing";
    }

    readonly property var sortedFileEntries: {
        const list = Daemon.fileEntries ? Daemon.fileEntries.slice() : [];
        const field = root.sortField;
        const dir = root.sortAsc ? 1 : -1;
        list.sort(function(a, b) {
            if (!!a.is_dir !== !!b.is_dir) return a.is_dir ? -1 : 1;
            let cmp = 0;
            if (field === "modified") {
                cmp = Number(a.mtime_ms || 0) - Number(b.mtime_ms || 0);
            } else if (field === "size") {
                cmp = Number(a.size || 0) - Number(b.size || 0);
            } else {
                cmp = String(a.name || "").toLowerCase().localeCompare(String(b.name || "").toLowerCase());
            }
            if (cmp !== 0) return cmp * dir;
            return String(a.name || "").toLowerCase().localeCompare(String(b.name || "").toLowerCase());
        });
        return list;
    }

    function toggleSort(field) {
        if (root.sortField === field) {
            root.sortAsc = !root.sortAsc;
        } else {
            root.sortField = field;
            root.sortAsc = (field === "name");
        }
    }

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

    function formatEntrySize(entry) {
        if (!entry) return "—";
        const sz = Number(entry.size || 0);
        if (entry.is_dir) {
            if (sz > 0) return Daemon.formatBytes(sz);
            return Number(entry.item_count || 0) === 0 ? "Empty" : "0 B";
        }
        return sz > 0 ? Daemon.formatBytes(sz) : "0 B";
    }

    function formatFolderTooltip(entry) {
        if (!entry || !entry.is_dir) return "";
        const cnt = Number(entry.item_count || 0);
        const sz = Number(entry.size || 0);
        if (cnt === 0 && sz === 0) return "Empty folder";
        const itemsTxt = cnt + (cnt === 1 ? " item" : " items");
        return sz > 0 ? (itemsTxt + " · " + Daemon.formatBytes(sz) + " total") : itemsTxt;
    }

    function isSelected(relPath) {
        return root.selectedPaths.indexOf(relPath) >= 0;
    }

    function clearSelection(resetFocus) {
        root.selectedPaths = [];
        root.selectionAnchorIndex = -1;
        if (resetFocus) root.focusedIndex = -1;
    }

    function selectAllEntries() {
        const list = root.sortedFileEntries || [];
        let out = [];
        for (let i = 0; i < list.length; i++) out.push(list[i].rel_path);
        root.selectedPaths = out;
        if (list.length > 0 && root.selectionAnchorIndex < 0) {
            root.selectionAnchorIndex = 0;
        }
        if (list.length > 0 && root.focusedIndex < 0) {
            root.focusedIndex = 0;
        }
    }

    function ensureIndexVisible(idx) {
        if (idx < 0 || idx >= root.sortedFileEntries.length) return;
        fileList.positionViewAtIndex(idx, ListView.Contain);
    }

    function selectSingleIndex(idx) {
        const list = root.sortedFileEntries || [];
        if (idx < 0 || idx >= list.length) return;
        root.focusedIndex = idx;
        root.selectionAnchorIndex = idx;
        root.selectedPaths = [list[idx].rel_path];
        root.ensureIndexVisible(idx);
    }

    function toggleIndexSelection(idx) {
        const list = root.sortedFileEntries || [];
        if (idx < 0 || idx >= list.length) return;
        const p = list[idx].rel_path;
        let next = root.selectedPaths.slice();
        const existing = next.indexOf(p);
        if (existing >= 0) {
            next.splice(existing, 1);
        } else {
            next.push(p);
        }
        root.selectedPaths = next;
        root.focusedIndex = idx;
        root.selectionAnchorIndex = idx;
        root.ensureIndexVisible(idx);
    }

    function selectRangeTo(idx) {
        const list = root.sortedFileEntries || [];
        if (idx < 0 || idx >= list.length) return;
        const anchor = (root.selectionAnchorIndex >= 0 && root.selectionAnchorIndex < list.length)
                       ? root.selectionAnchorIndex
                       : (root.focusedIndex >= 0 && root.focusedIndex < list.length ? root.focusedIndex : idx);
        const lo = Math.min(anchor, idx);
        const hi = Math.max(anchor, idx);
        let next = [];
        for (let i = lo; i <= hi; i++) next.push(list[i].rel_path);
        root.selectedPaths = next;
        root.selectionAnchorIndex = anchor;
        root.focusedIndex = idx;
        root.ensureIndexVisible(idx);
    }

    function handleItemClick(idx, item, modifiers) {
        if (modifiers & Qt.ShiftModifier) {
            root.selectRangeTo(idx);
        } else if (modifiers & Qt.ControlModifier) {
            root.toggleIndexSelection(idx);
        } else {
            root.selectSingleIndex(idx);
        }
    }

    function moveFocusBy(delta, extendRange) {
        const list = root.sortedFileEntries || [];
        if (list.length === 0) return;
        let nextIdx = root.focusedIndex;
        if (nextIdx < 0) {
            nextIdx = delta >= 0 ? 0 : (list.length - 1);
        } else {
            nextIdx = Math.max(0, Math.min(list.length - 1, nextIdx + delta));
        }
        if (extendRange) root.selectRangeTo(nextIdx);
        else root.selectSingleIndex(nextIdx);
    }

    function moveFocusTo(targetIdx, extendRange) {
        const list = root.sortedFileEntries || [];
        if (list.length === 0) return;
        const clamped = Math.max(0, Math.min(list.length - 1, targetIdx));
        if (extendRange) root.selectRangeTo(clamped);
        else root.selectSingleIndex(clamped);
    }

    function selectedEntries() {
        const list = root.sortedFileEntries || [];
        const sel = root.selectedPaths || [];
        let out = [];
        for (let i = 0; i < list.length; i++) {
            if (sel.indexOf(list[i].rel_path) >= 0) out.push(list[i]);
        }
        return out;
    }

    function focusedOrSelectedSingleItem() {
        const list = root.sortedFileEntries || [];
        if (root.focusedIndex >= 0 && root.focusedIndex < list.length) {
            return list[root.focusedIndex];
        }
        const sel = root.selectedEntries();
        return sel.length > 0 ? sel[0] : null;
    }

    function openItemDefault(item) {
        if (!item) return;
        if (item.is_dir) {
            Daemon.browsePath(item.rel_path);
        } else if (root.isImageExt(item.ext)) {
            root.previewImageRel = item.rel_path;
            root.previewImageName = item.name;
        } else {
            Daemon.openDriveItem(item.rel_path);
        }
    }

    function startRename(item) {
        if (!item) return;
        root.renamingRelPath = item.rel_path;
        root.renamingOriginalName = item.name;
        root.renamingIsDir = !!item.is_dir;
        renameInput.text = item.name;
        renameInput.forceActiveFocus();
        renameInput.selectAll();
    }

    function startMove(item) {
        if (!item) return;
        root.movingItems = [item];
        moveOverlay.focusIdx = 0;
        Daemon.refreshAllFolders();
    }

    function startMoveSelected() {
        const items = root.selectedEntries();
        if (items.length === 0) return;
        root.movingItems = items;
        moveOverlay.focusIdx = 0;
        Daemon.refreshAllFolders();
    }

    function startDelete(item) {
        if (!item) return;
        root.pendingDeleteItems = [item];
    }

    function startDeleteSelected() {
        let items = root.selectedEntries();
        if (items.length === 0) {
            const single = root.focusedOrSelectedSingleItem();
            if (single) items = [single];
        }
        if (items.length === 0) return;
        root.pendingDeleteItems = items;
    }

    // Keep selection coherent when navigating folders, searching, or deleting items
    Connections {
        target: Daemon
        function onFilesChanged() {
            if (Daemon.currentPath !== root.lastSelectionDir || Daemon.searchQuery !== root.lastSelectionQuery) {
                root.lastSelectionDir = Daemon.currentPath;
                root.lastSelectionQuery = Daemon.searchQuery;
                root.clearSelection(true);
                return;
            }
            const list = root.sortedFileEntries || [];
            if (root.selectedPaths.length > 0) {
                let valid = {};
                for (let i = 0; i < list.length; i++) valid[list[i].rel_path] = true;
                let kept = [];
                for (let j = 0; j < root.selectedPaths.length; j++) {
                    if (valid[root.selectedPaths[j]]) kept.push(root.selectedPaths[j]);
                }
                if (kept.length !== root.selectedPaths.length) {
                    root.selectedPaths = kept;
                }
            }
            if (root.focusedIndex >= list.length) {
                root.focusedIndex = list.length - 1;
            }
        }
    }

    // Keyboard-first shortcuts (cleanly disabled while typing or in modals)
    Shortcut {
        sequences: ["/", "Ctrl+F"]
        enabled: root.currentTab === 0 && !root.anyModalOpen && (!root.typingInField || (activeFocusItem !== searchFieldWide && activeFocusItem !== searchFieldCompact))
        onActivated: {
            if (mainStack.stackToolbar) {
                searchFieldCompact.forceActiveFocus();
                searchFieldCompact.selectAll();
            } else {
                searchFieldWide.forceActiveFocus();
                searchFieldWide.selectAll();
            }
        }
    }
    Shortcut {
        sequence: "Ctrl+N"
        enabled: root.currentTab === 0 && !root.anyModalOpen
        onActivated: {
            root.showNewFolderBar = true;
            inlineFolderName.text = "";
            inlineFolderName.forceActiveFocus();
        }
    }
    Shortcut {
        sequence: "Ctrl+A"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.selectAllEntries()
    }
    Shortcut {
        sequence: "Escape"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField
        onActivated: {
            if (root.showNewFolderBar) {
                root.showNewFolderBar = false;
            } else if (root.selectedPaths.length > 0) {
                root.clearSelection(false);
            } else if (Daemon.searchQuery.length > 0) {
                Daemon.setSearchQuery("");
            }
        }
    }
    Shortcut {
        sequence: "Backspace"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && Daemon.currentPath.length > 0
        onActivated: Daemon.navigateUp()
    }
    Shortcut {
        sequence: "Alt+Left"
        enabled: root.currentTab === 0 && !root.anyModalOpen && Daemon.currentPath.length > 0
        onActivated: Daemon.navigateUp()
    }
    Shortcut {
        sequence: "Down"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusBy(1, false)
    }
    Shortcut {
        sequence: "Up"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusBy(-1, false)
    }
    Shortcut {
        sequence: "Shift+Down"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusBy(1, true)
    }
    Shortcut {
        sequence: "Shift+Up"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusBy(-1, true)
    }
    Shortcut {
        sequence: "Left"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && Daemon.currentPath.length > 0
        onActivated: Daemon.navigateUp()
    }
    Shortcut {
        sequence: "Right"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: {
            const item = root.focusedOrSelectedSingleItem();
            if (item && item.is_dir) Daemon.browsePath(item.rel_path);
        }
    }
    Shortcut {
        sequence: "Home"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusTo(0, false)
    }
    Shortcut {
        sequence: "Shift+Home"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusTo(0, true)
    }
    Shortcut {
        sequence: "End"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusTo(root.sortedFileEntries.length - 1, false)
    }
    Shortcut {
        sequence: "Shift+End"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: root.moveFocusTo(root.sortedFileEntries.length - 1, true)
    }
    Shortcut {
        sequence: "Space"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: {
            const idx = root.focusedIndex >= 0 ? root.focusedIndex : 0;
            root.toggleIndexSelection(idx);
        }
    }
    Shortcut {
        sequences: ["Return", "Enter"]
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: {
            const item = root.focusedOrSelectedSingleItem();
            if (item) root.openItemDefault(item);
        }
    }
    Shortcut {
        sequence: "Delete"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && (root.selectedPaths.length > 0 || root.focusedIndex >= 0)
        onActivated: root.startDeleteSelected()
    }
    Shortcut {
        sequence: "F2"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField
        onActivated: {
            const sel = root.selectedEntries();
            if (sel.length === 1) {
                root.startRename(sel[0]);
            } else if (sel.length === 0 && root.focusedIndex >= 0 && root.focusedIndex < root.sortedFileEntries.length) {
                root.startRename(root.sortedFileEntries[root.focusedIndex]);
            }
        }
    }
    Shortcut {
        sequence: "Ctrl+1"
        enabled: !root.anyModalOpen
        onActivated: { root.currentTab = 0; Daemon.refreshFiles(); }
    }
    Shortcut {
        sequence: "Ctrl+2"
        enabled: !root.anyModalOpen
        onActivated: root.currentTab = 1
    }
    Shortcut {
        sequence: "Ctrl+3"
        enabled: !root.anyModalOpen
        onActivated: root.currentTab = 2
    }
    Shortcut {
        sequence: "Ctrl+,"
        onActivated: root.showSettingsModal = !root.showSettingsModal
    }

    // Crisp monochrome 24x24 vector line icons (never hijacked by system color emoji fonts!)
    component LineGlyph: Item {
        id: lineGlyph
        property string name: "trash"
        property int iconSize: 16
        property color glyphColor: Theme.muted
        property real strokeWidth: 1.75
        implicitWidth: iconSize
        implicitHeight: iconSize

        readonly property string svgPath: {
            if (name === "trash") {
                return "M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 11v5M14 11v5";
            }
            if (name === "settings") {
                return "M12 8.75a3.25 3.25 0 1 0 0 6.5a3.25 3.25 0 1 0 0-6.5"
                     + "M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33a1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09a1.65 1.65 0 0 0-1.08-1.51a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82a1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09a1.65 1.65 0 0 0 1.51-1.08a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51a1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z";
            }
            return "";
        }

        Shape {
            anchors.fill: parent
            preferredRendererType: Shape.CurveRenderer
            ShapePath {
                strokeColor: lineGlyph.glyphColor
                fillColor: "transparent"
                strokeWidth: lineGlyph.strokeWidth
                capStyle: ShapePath.RoundCap
                joinStyle: ShapePath.RoundJoin
                scale: Qt.size(lineGlyph.iconSize / 24.0, lineGlyph.iconSize / 24.0)
                PathSvg { path: lineGlyph.svgPath }
            }
        }
    }

    component TrashGlyph: LineGlyph {
        name: "trash"
    }

    component SelectionCheck: Rectangle {
        property bool checked: false
        property bool partial: false
        readonly property alias hovered: checkHover.containsMouse
        signal toggled()

        implicitWidth: 18
        implicitHeight: 18
        radius: 5
        color: (checked || partial) ? Theme.accent : "transparent"
        border.width: (checked || partial) ? 0 : 1.5
        border.color: checkHover.containsMouse ? Theme.accent : Theme.muted

        Text {
            visible: parent.checked || parent.partial
            anchors.centerIn: parent
            text: parent.checked ? "✓" : "−"
            color: Theme.onAccent
            font.pixelSize: 11
            font.weight: Font.Bold
        }
        MouseArea {
            id: checkHover
            anchors.fill: parent
            anchors.margins: -6
            hoverEnabled: true
            cursorShape: Qt.PointingHandCursor
            onClicked: function(mouse) {
                mouse.accepted = true;
                parent.toggled();
            }
        }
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

        // === ADAPTIVE SIDEBAR (Files · Pairing · Trash + Settings & Ambient Vault Footer) ===
        Rectangle {
            Layout.preferredWidth: root.compactRail ? 64 : 212
            Layout.minimumWidth: root.compactRail ? 64 : 212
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

                // Pure Workspace Navigation: Files · Pairing · Trash
                Repeater {
                    model: [
                        { label: "Files", icon: "▣", trash: false },
                        { label: "Pairing", icon: "◎", trash: false },
                        { label: "Trash", icon: "", trash: true }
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
                            Item {
                                Layout.alignment: Qt.AlignVCenter | (root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft)
                                Layout.fillWidth: root.compactRail
                                Layout.preferredWidth: root.compactRail ? 20 : 18
                                Layout.preferredHeight: 18
                                Text {
                                    visible: !modelData.trash
                                    anchors.centerIn: parent
                                    text: modelData.icon
                                    color: root.currentTab === index ? Theme.accent : Theme.muted
                                    font.pixelSize: root.compactRail ? 16 : 14
                                }
                                TrashGlyph {
                                    visible: !!modelData.trash
                                    anchors.centerIn: parent
                                    iconSize: root.compactRail ? 16 : 15
                                    glyphColor: root.currentTab === index ? Theme.accent : Theme.muted
                                }
                            }
                            Text {
                                visible: !root.compactRail
                                text: modelData.label
                                color: root.currentTab === index ? Theme.foreground : Theme.muted
                                font.pixelSize: 14
                                font.weight: root.currentTab === index ? Font.DemiBold : Font.Normal
                                Layout.fillWidth: true
                            }
                            // Pairing request badge dot
                            Rectangle {
                                visible: !root.compactRail && index === 1 && Daemon.pendingPairs.length > 0
                                width: 8
                                height: 8
                                radius: 4
                                color: Theme.accent
                            }
                            // Quiet Trash count pill
                            Text {
                                visible: !root.compactRail && index === 2 && Daemon.trash.length > 0
                                text: String(Daemon.trash.length)
                                color: Theme.muted
                                font.family: "monospace"
                                font.pixelSize: 11
                            }
                        }

                        // Compact-mode notification badge dot
                        Rectangle {
                            visible: root.compactRail
                                     && ((index === 1 && Daemon.pendingPairs.length > 0)
                                         || (index === 2 && Daemon.trash.length > 0))
                            anchors.top: parent.top
                            anchors.right: parent.right
                            anchors.margins: 7
                            width: 7
                            height: 7
                            radius: 4
                            color: index === 1 ? Theme.accent : Theme.muted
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

                // Settings button anchored cleanly above ambient status footer
                Rectangle {
                    Layout.fillWidth: true
                    height: 38
                    radius: 9
                    color: root.showSettingsModal
                           ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                           : (settingsNavHover.containsMouse ? Theme.surfaceAlt : "transparent")
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.compactRail ? 0 : 12
                        anchors.rightMargin: root.compactRail ? 0 : 12
                        spacing: 10
                        Item {
                            Layout.alignment: Qt.AlignVCenter | (root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft)
                            Layout.fillWidth: root.compactRail
                            Layout.preferredWidth: root.compactRail ? 20 : 18
                            Layout.preferredHeight: 18
                            LineGlyph {
                                anchors.centerIn: parent
                                name: "settings"
                                iconSize: root.compactRail ? 16 : 15
                                glyphColor: (root.showSettingsModal || settingsNavHover.containsMouse) ? Theme.accent : Theme.muted
                            }
                        }
                        Text {
                            visible: !root.compactRail
                            text: "Settings"
                            color: root.showSettingsModal ? Theme.foreground : Theme.muted
                            font.pixelSize: 13
                            font.weight: root.showSettingsModal ? Font.DemiBold : Font.Normal
                            Layout.fillWidth: true
                        }
                    }
                    MouseArea {
                        id: settingsNavHover
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: root.showSettingsModal = true
                    }
                    ToolTip.visible: root.compactRail && settingsNavHover.containsMouse
                    ToolTip.text: "Settings (Ctrl+,)"
                }

                Rectangle {
                    Layout.fillWidth: true
                    Layout.topMargin: 6
                    Layout.bottomMargin: 8
                    height: 1
                    color: Theme.border
                }

                // Ambient Proton-Drive-style Sync Status & Vault Footer
                ColumnLayout {
                    id: sidebarFooter
                    readonly property string healthState: Daemon.syncHealth.state || (Daemon.trustedPeers.length === 0 ? "unpaired" : "idle")
                    readonly property bool isSyncing: healthState === "syncing" || !!Daemon.progress.active
                    readonly property bool isPending: healthState === "pending"
                    readonly property bool isSynced: healthState === "synced"
                    readonly property int syncedCount: Number(Daemon.syncHealth.synced_peers || 0)
                    readonly property int totalCount: Number(Daemon.syncHealth.total_peers || Daemon.trustedPeers.length)
                    Layout.fillWidth: true
                    Layout.leftMargin: root.compactRail ? 0 : 6
                    Layout.rightMargin: root.compactRail ? 0 : 6
                    Layout.bottomMargin: 4
                    spacing: 6

                    RowLayout {
                        Layout.alignment: root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft
                        spacing: 7
                        Rectangle {
                            id: footerDot
                            width: 8
                            height: 8
                            radius: 4
                            color: !Daemon.connected
                                   ? Theme.danger
                                   : (sidebarFooter.isSyncing || sidebarFooter.isPending)
                                     ? root.amberColor
                                     : (sidebarFooter.isSynced ? Theme.success : Qt.rgba(Theme.muted.r, Theme.muted.g, Theme.muted.b, 0.55))
                            SequentialAnimation on opacity {
                                running: sidebarFooter.isSyncing
                                loops: Animation.Infinite
                                NumberAnimation { from: 1.0; to: 0.30; duration: 650; easing.type: Easing.InOutSine }
                                NumberAnimation { from: 0.30; to: 1.0; duration: 650; easing.type: Easing.InOutSine }
                                onRunningChanged: if (!running) footerDot.opacity = 1.0
                            }
                        }
                        Text {
                            visible: !root.compactRail
                            text: !Daemon.connected
                                  ? "Starting daemon…"
                                  : sidebarFooter.isSyncing
                                    ? (function() {
                                        const ph = String(Daemon.progress.phase || "syncing");
                                        const verb = root.activityVerb(ph);
                                        const spd = Number(Daemon.progress.speed_bps || 0);
                                        const fd = Number(Daemon.progress.files_done || 0);
                                        const ft = Number(Daemon.progress.files_total || 0);
                                        if ((ph === "importing" || ph === "indexing") && ft > 0) {
                                            return verb + " " + fd + "/" + ft + "…";
                                        }
                                        return spd > 0 ? (verb + " · " + Daemon.formatBytes(spd) + "/s") : (verb + "…");
                                    })()
                                    : sidebarFooter.isPending
                                      ? ("Pending (" + sidebarFooter.syncedCount + "/" + sidebarFooter.totalCount + ")")
                                      : sidebarFooter.isSynced
                                        ? "All devices synced"
                                        : (Daemon.trustedPeers.length === 0 ? "Not paired yet" : "No devices nearby")
                            color: Theme.foreground
                            font.pixelSize: 12
                            font.weight: Font.Medium
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }
                    }

                    Text {
                        visible: !root.compactRail
                        text: root.totalVaultFiles() + " files · " + Daemon.formatBytes(root.totalVaultBytes())
                        color: Theme.muted
                        font.pixelSize: 11
                        opacity: 0.85
                        elide: Text.ElideRight
                        Layout.fillWidth: true
                    }

                    // Explicit, intentional shortcut to open ~/Valise in Folio
                    Rectangle {
                        visible: !root.compactRail
                        Layout.fillWidth: true
                        Layout.topMargin: 2
                        height: 28
                        radius: 7
                        color: openVaultHover.containsMouse ? Theme.surfaceAlt : Theme.background
                        border.width: 1
                        border.color: Theme.border
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: 9
                            anchors.rightMargin: 9
                            spacing: 6
                            Text {
                                text: "~/Valise"
                                color: Theme.muted
                                font.family: "monospace"
                                font.pixelSize: 11
                                elide: Text.ElideMiddle
                                Layout.fillWidth: true
                            }
                            Text {
                                text: "↗"
                                color: openVaultHover.containsMouse ? Theme.accent : Theme.muted
                                font.pixelSize: 11
                            }
                        }
                        MouseArea {
                            id: openVaultHover
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: Daemon.openVaultFolder()
                        }
                        ToolTip.visible: openVaultHover.containsMouse
                        ToolTip.text: "Open vault folder in file manager"
                    }
                }
            }
        }

        // === MAIN VIEWPORT ===
        StackLayout {
            id: mainStack
            readonly property bool stackToolbar: width < 720
            readonly property bool hideModifiedCol: width < 580
            Layout.fillWidth: true
            Layout.minimumWidth: 0
            Layout.fillHeight: true
            clip: true
            currentIndex: root.currentTab

            // =================================================================
            // TAB 0: FILES (SORTABLE LIST + VISUAL GRID + INLINE CONFLICTS)
            // =================================================================
            ColumnLayout {
                spacing: 0

                // Responsive Toolbar with 2px Gold Sync Line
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

                        Rectangle {
                            visible: headerSyncTrack.determinate
                            height: parent.height
                            width: Math.max(24, parent.width * Math.min(1.0, headerSyncTrack.bytesDone / Math.max(1, headerSyncTrack.bytesTotal)))
                            color: Theme.accent
                            Behavior on width { NumberAnimation { duration: 180; easing.type: Easing.OutCubic } }
                        }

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
                            spacing: 8

                            ActionBtn {
                                visible: Daemon.currentPath.length > 0
                                subtle: true
                                text: "←"
                                implicitWidth: 32
                                onClicked: Daemon.navigateUp()
                            }

                            // Breadcrumb Trail + Live 3-State Sync Dot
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

                                    Item {
                                        id: headerStatusDot
                                        visible: Daemon.currentPath.length === 0
                                        width: 18
                                        height: 18
                                        anchors.verticalCenter: parent.verticalCenter
                                        readonly property string healthState: Daemon.syncHealth.state || (Daemon.trustedPeers.length === 0 ? "unpaired" : "idle")
                                        readonly property int syncedCount: Number(Daemon.syncHealth.synced_peers || 0)
                                        readonly property int totalCount: Number(Daemon.syncHealth.total_peers || Daemon.trustedPeers.length)
                                        readonly property bool isSyncing: healthState === "syncing" || !!Daemon.progress.active
                                        readonly property bool isPending: healthState === "pending"
                                        readonly property bool isSynced: healthState === "synced"

                                        Rectangle {
                                            id: dotCircle
                                            anchors.centerIn: parent
                                            width: 8
                                            height: 8
                                            radius: 4
                                            color: (headerStatusDot.isSyncing || headerStatusDot.isPending)
                                                   ? root.amberColor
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
                                                    root.currentTab = 1;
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
                                                            : "No paired devices nearby · Click to check"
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
                                id: searchFieldWide
                                visible: !mainStack.stackToolbar
                                Layout.preferredWidth: Math.min(190, Math.max(120, mainStack.width * 0.21))
                                Layout.minimumWidth: 100
                                implicitHeight: 32
                                placeholderText: "Search (/)"
                                text: Daemon.searchQuery
                                onTextChanged: if (text !== Daemon.searchQuery) Daemon.setSearchQuery(text)
                                Keys.onEscapePressed: { Daemon.setSearchQuery(""); focus = false; }
                                Keys.onDownPressed: {
                                    if (root.sortedFileEntries.length > 0) {
                                        focus = false;
                                        root.moveFocusTo(0, false);
                                    }
                                }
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
                                onClicked: root.openFolderPicker()
                            }

                            ActionBtn {
                                visible: !mainStack.stackToolbar
                                text: "+ Files"
                                primary: true
                                onClicked: Daemon.pickAndImportFiles()
                            }
                        }

                        // Compact second row on narrow / tiled windows
                        Flow {
                            visible: mainStack.stackToolbar
                            Layout.fillWidth: true
                            spacing: 8

                            TextField {
                                id: searchFieldCompact
                                width: Math.min(200, Math.max(120, filesToolbarCol.width * 0.42))
                                height: 32
                                placeholderText: "Search..."
                                text: Daemon.searchQuery
                                onTextChanged: if (text !== Daemon.searchQuery) Daemon.setSearchQuery(text)
                                Keys.onEscapePressed: { Daemon.setSearchQuery(""); focus = false; }
                                Keys.onDownPressed: {
                                    if (root.sortedFileEntries.length > 0) {
                                        focus = false;
                                        root.moveFocusTo(0, false);
                                    }
                                }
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
                                onClicked: root.openFolderPicker()
                            }

                            ActionBtn {
                                text: "+ Files"
                                primary: true
                                onClicked: Daemon.pickAndImportFiles()
                            }
                        }
                    }
                }

                // Slim Live Activity Banner (Copying / Indexing / Syncing — only visible when active!)
                Rectangle {
                    visible: !!Daemon.progress.active
                    Layout.fillWidth: true
                    height: 36
                    color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.08)
                    Rectangle {
                        anchors.bottom: parent.bottom
                        width: parent.width
                        height: 1
                        color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.22)
                    }
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin
                        anchors.rightMargin: root.pageMargin
                        spacing: 10

                        Rectangle {
                            width: 7
                            height: 7
                            radius: 4
                            color: Theme.accent
                        }

                        Text {
                            Layout.fillWidth: true
                            elide: Text.ElideMiddle
                            color: Theme.foreground
                            font.pixelSize: 12
                            font.weight: Font.Medium
                            text: {
                                const ph = String(Daemon.progress.phase || "syncing");
                                const verb = root.activityVerb(ph);
                                const file = String(Daemon.progress.current_file || "");
                                const peer = String(Daemon.progress.peer_name || "");
                                if ((ph === "importing" || ph === "indexing") && file.length > 0) {
                                    return verb + " " + file;
                                }
                                if (peer.length > 0 && file.length > 0 && file.indexOf(peer) < 0) {
                                    return verb + " with " + peer + " · " + file;
                                }
                                if (peer.length > 0) return verb + " with " + peer + "…";
                                return file.length > 0 ? (verb + " " + file) : (verb + "…");
                            }
                        }

                        Text {
                            color: Theme.accent
                            font.pixelSize: 12
                            font.family: "monospace"
                            text: {
                                const fd = Number(Daemon.progress.files_done || 0);
                                const ft = Number(Daemon.progress.files_total || 0);
                                const bd = Number(Daemon.progress.bytes_done || 0);
                                const bt = Number(Daemon.progress.bytes_total || 0);
                                const spd = Number(Daemon.progress.speed_bps || 0);
                                let parts = [];
                                if (ft > 0) parts.push(fd + " / " + ft);
                                if (bt > 0) parts.push(Daemon.formatBytes(bd) + " / " + Daemon.formatBytes(bt));
                                if (spd > 0) parts.push(Daemon.formatBytes(spd) + "/s");
                                return parts.join(" · ");
                            }
                        }

                        ActionBtn {
                            subtle: true
                            text: "Cancel"
                            implicitHeight: 24
                            onClicked: Daemon.cancelTransfer()
                        }
                    }
                }

                // Inline Conflicts Banner (visible ONLY when a sync conflict needs your decision!)
                Rectangle {
                    visible: Daemon.conflicts.length > 0
                    Layout.fillWidth: true
                    Layout.preferredHeight: conflictBannerCol.implicitHeight + 20
                    implicitHeight: conflictBannerCol.implicitHeight + 20
                    color: Qt.rgba(root.amberColor.r, root.amberColor.g, root.amberColor.b, 0.10)
                    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Qt.rgba(root.amberColor.r, root.amberColor.g, root.amberColor.b, 0.35) }
                    ColumnLayout {
                        id: conflictBannerCol
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin
                        anchors.rightMargin: root.pageMargin
                        anchors.topMargin: 10
                        anchors.bottomMargin: 10
                        spacing: 8
                        Text {
                            text: "Sync conflict (" + Daemon.conflicts.length + ") — choose which version to keep"
                            color: root.amberColor
                            font.pixelSize: 13
                            font.weight: Font.DemiBold
                        }
                        Repeater {
                            model: Daemon.conflicts
                            delegate: RowLayout {
                                required property var modelData
                                Layout.fillWidth: true
                                spacing: 10
                                ColumnLayout {
                                    Layout.fillWidth: true
                                    spacing: 1
                                    Text { text: modelData.canonical_rel_path; color: Theme.foreground; font.pixelSize: 13; elide: Text.ElideMiddle; Layout.fillWidth: true }
                                    Text { text: modelData.conflict_rel_path; color: Theme.muted; font.pixelSize: 11; elide: Text.ElideMiddle; Layout.fillWidth: true }
                                }
                                ActionBtn { text: "Keep Main"; onClicked: Daemon.resolveConflict(modelData.folder_id, modelData.conflict_rel_path, "keep_canonical") }
                                ActionBtn { text: "Keep Copy"; positive: true; onClicked: Daemon.resolveConflict(modelData.folder_id, modelData.conflict_rel_path, "keep_conflict") }
                            }
                        }
                    }
                }

                // Crisp inline New Folder bar
                Rectangle {
                    visible: root.showNewFolderBar
                    Layout.fillWidth: true
                    height: 52
                    color: Theme.surface
                    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border }
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin
                        anchors.rightMargin: root.pageMargin
                        spacing: 10
                        Text { text: "▣"; color: Theme.accent; font.pixelSize: 15 }
                        TextField {
                            id: inlineFolderName
                            Layout.fillWidth: true
                            implicitHeight: 32
                            placeholderText: "New folder name..."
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
                                if (text.trim().length > 0) {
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
                                if (inlineFolderName.text.trim().length > 0) {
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
                    }
                }

                // Contextual Multi-Select Action Bar (appears when 1+ items are selected)
                Rectangle {
                    visible: root.hasSelection && root.sortedFileEntries.length > 0
                    Layout.fillWidth: true
                    height: 44
                    color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.10)
                    Rectangle {
                        anchors.bottom: parent.bottom
                        width: parent.width
                        height: 1
                        color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.28)
                    }
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin + 4
                        anchors.rightMargin: root.pageMargin + 4
                        spacing: 10

                        SelectionCheck {
                            Layout.preferredWidth: 18
                            Layout.preferredHeight: 18
                            checked: root.allSelected
                            partial: root.hasSelection && !root.allSelected
                            onToggled: root.allSelected ? root.clearSelection(false) : root.selectAllEntries()
                        }

                        Text {
                            text: {
                                const n = root.selectedPaths.length;
                                const label = n + " selected";
                                return root.selectedTotalBytes > 0
                                       ? (label + " · " + Daemon.formatBytes(root.selectedTotalBytes))
                                       : label;
                            }
                            color: Theme.foreground
                            font.pixelSize: 13
                            font.weight: Font.DemiBold
                        }

                        ActionBtn {
                            subtle: true
                            implicitHeight: 28
                            text: root.allSelected ? "Deselect all" : "Select all"
                            onClicked: root.allSelected ? root.clearSelection(false) : root.selectAllEntries()
                        }

                        Item { Layout.fillWidth: true }

                        ActionBtn {
                            visible: root.selectedPaths.length === 1
                            subtle: true
                            implicitHeight: 28
                            text: "Rename"
                            onClicked: {
                                const sel = root.selectedEntries();
                                if (sel.length === 1) root.startRename(sel[0]);
                            }
                        }

                        ActionBtn {
                            implicitHeight: 28
                            text: "Move"
                            onClicked: root.startMoveSelected()
                        }

                        ActionBtn {
                            danger: true
                            implicitHeight: 28
                            text: "Delete"
                            onClicked: root.startDeleteSelected()
                        }

                        ActionBtn {
                            subtle: true
                            implicitHeight: 28
                            text: "×"
                            implicitWidth: 28
                            ToolTip.visible: hovered
                            ToolTip.text: "Clear selection (Esc)"
                            onClicked: root.clearSelection(false)
                        }
                    }
                }

                // Clickable Sortable Column Headers (List View)
                Rectangle {
                    visible: root.sortedFileEntries.length > 0
                    Layout.fillWidth: true
                    height: 36
                    color: Theme.background
                    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border; opacity: 0.6 }
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin + 4
                        anchors.rightMargin: root.pageMargin + 4
                        spacing: 12

                        SelectionCheck {
                            Layout.preferredWidth: 18
                            Layout.preferredHeight: 18
                            checked: root.allSelected
                            partial: root.hasSelection && !root.allSelected
                            onToggled: root.allSelected ? root.clearSelection(false) : root.selectAllEntries()
                        }

                        Item {
                            Layout.fillWidth: true
                            height: parent.height
                            Text {
                                anchors.verticalCenter: parent.verticalCenter
                                text: "NAME" + (root.sortField === "name" ? (root.sortAsc ? " ↑" : " ↓") : "")
                                color: root.sortField === "name" ? Theme.accent : Theme.muted
                                font.pixelSize: 11
                                font.weight: Font.DemiBold
                            }
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: root.toggleSort("name")
                            }
                        }

                        Item {
                            visible: !mainStack.hideModifiedCol
                            Layout.preferredWidth: 130
                            height: parent.height
                            Text {
                                anchors.verticalCenter: parent.verticalCenter
                                text: "MODIFIED" + (root.sortField === "modified" ? (root.sortAsc ? " ↑" : " ↓") : "")
                                color: root.sortField === "modified" ? Theme.accent : Theme.muted
                                font.pixelSize: 11
                                font.weight: Font.DemiBold
                            }
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: root.toggleSort("modified")
                            }
                        }

                        Item {
                            Layout.preferredWidth: mainStack.hideModifiedCol ? 78 : 96
                            height: parent.height
                            Text {
                                anchors.verticalCenter: parent.verticalCenter
                                text: "SIZE" + (root.sortField === "size" ? (root.sortAsc ? " ↑" : " ↓") : "")
                                color: root.sortField === "size" ? Theme.accent : Theme.muted
                                font.pixelSize: 11
                                font.weight: Font.DemiBold
                            }
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: root.toggleSort("size")
                            }
                        }

                        Item { Layout.preferredWidth: 136 }
                    }
                }

                // Drag & Drop File/Folder Area (holds Empty State, List View, or Visual Grid View)
                Item {
                    Layout.fillWidth: true
                    Layout.fillHeight: true

                    DropArea {
                        id: dropArea
                        anchors.fill: parent
                        onDropped: function(drop) {
                            if (drop.hasUrls) {
                                let list = [];
                                for (let i = 0; i < drop.urls.length; i++) list.push(drop.urls[i].toString());
                                Daemon.importUrls(list);
                            }
                        }
                    }

                    // Calm Empty State
                    ColumnLayout {
                        visible: root.sortedFileEntries.length === 0
                        anchors.centerIn: parent
                        width: Math.min(400, parent.width - 48)
                        spacing: 10
                        Image {
                            source: "qrc:/qt/qml/Valise/qml/valise-logo.svg"
                            sourceSize: Qt.size(44, 44)
                            width: 44
                            height: 44
                            opacity: 0.72
                            Layout.alignment: Qt.AlignHCenter
                        }
                        Text {
                            text: Daemon.searchQuery.length > 0 ? "No matching files" : "Your vault is empty"
                            color: Theme.foreground
                            font.pixelSize: 16
                            font.weight: Font.Medium
                            Layout.alignment: Qt.AlignHCenter
                        }
                        Text {
                            text: Daemon.searchQuery.length > 0
                                  ? "Try a different search term."
                                  : "Drag & drop files here, drop directly into ~/Valise, or include files and folders."
                            color: Theme.muted
                            font.pixelSize: 13
                            wrapMode: Text.Wrap
                            horizontalAlignment: Text.AlignHCenter
                            Layout.fillWidth: true
                        }
                        RowLayout {
                            visible: Daemon.searchQuery.length === 0
                            Layout.alignment: Qt.AlignHCenter
                            Layout.topMargin: 6
                            spacing: 10
                            ActionBtn { text: "+ Include Folder"; onClicked: root.openFolderPicker() }
                            ActionBtn { text: "+ Include Files"; primary: true; onClicked: Daemon.pickAndImportFiles() }
                        }
                    }

                    // === LIST VIEW ===
                    ListView {
                        id: fileList
                        visible: root.sortedFileEntries.length > 0
                        anchors.fill: parent
                        clip: true
                        model: root.sortedFileEntries
                        ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

                        // Clicking empty area below items clears selection cleanly
                        MouseArea {
                            anchors.fill: parent
                            z: -1
                            onClicked: root.clearSelection(false)
                        }

                        delegate: Rectangle {
                            id: fileRow
                            required property int index
                            required property var modelData
                            readonly property bool isSelected: root.selectedPaths.indexOf(modelData.rel_path) >= 0
                            readonly property bool isFocused: root.focusedIndex === index
                            readonly property bool rowHovered: rowHover.hovered
                                                               || rowCheck.hovered
                                                               || renameBtn.hovered
                                                               || moveBtn.hovered
                                                               || (openBtn.visible && openBtn.hovered)
                                                               || delBtn.hovered
                            readonly property bool itemPending: Daemon.pendingPaths.indexOf(modelData.rel_path) >= 0
                            readonly property bool syncInFlight: !!Daemon.progress.active || (Daemon.syncHealth.state || "") === "syncing"
                            readonly property bool isImage: !modelData.is_dir && root.isImageExt(modelData.ext)
                            width: fileList.width
                            height: 48
                            color: isSelected
                                   ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, rowHovered ? 0.18 : 0.13)
                                   : (rowHovered
                                      ? Theme.surfaceAlt
                                      : (itemPending
                                         ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.065)
                                         : "transparent"))
                            Behavior on color { ColorAnimation { duration: 160 } }

                            HoverHandler { id: rowHover }

                            // Crisp left accent rail for keyboard focus / selection
                            Rectangle {
                                visible: fileRow.isFocused || fileRow.isSelected
                                anchors.left: parent.left
                                anchors.top: parent.top
                                anchors.bottom: parent.bottom
                                width: fileRow.isFocused ? 3 : 2
                                color: Theme.accent
                                opacity: fileRow.isFocused ? 1.0 : 0.55
                            }

                            Rectangle {
                                anchors.bottom: parent.bottom
                                anchors.left: parent.left
                                anchors.right: parent.right
                                anchors.leftMargin: root.pageMargin
                                anchors.rightMargin: root.pageMargin
                                height: 1
                                color: Theme.border
                                opacity: 0.35
                            }

                            MouseArea {
                                id: rowArea
                                anchors.fill: parent
                                acceptedButtons: Qt.LeftButton
                                cursorShape: Qt.PointingHandCursor
                                onClicked: function(mouse) {
                                    root.handleItemClick(fileRow.index, fileRow.modelData, mouse.modifiers);
                                }
                                onDoubleClicked: root.openItemDefault(fileRow.modelData)
                            }

                            RowLayout {
                                anchors.fill: parent
                                anchors.leftMargin: root.pageMargin + 4
                                anchors.rightMargin: root.pageMargin + 4
                                spacing: 12

                                // Multi-select checkbox (always aligned; shows on hover or when selecting)
                                SelectionCheck {
                                    id: rowCheck
                                    Layout.preferredWidth: 18
                                    Layout.preferredHeight: 18
                                    checked: fileRow.isSelected
                                    opacity: (fileRow.isSelected || fileRow.rowHovered || root.hasSelection) ? 1.0 : 0.0
                                    Behavior on opacity { NumberAnimation { duration: 110 } }
                                    onToggled: root.toggleIndexSelection(fileRow.index)
                                }

                                // Clean Icon Tile OR Local Image Thumbnail
                                Rectangle {
                                    Layout.preferredWidth: 32
                                    Layout.preferredHeight: 32
                                    implicitWidth: 32
                                    implicitHeight: 32
                                    radius: 7
                                    clip: true
                                    color: Qt.rgba(
                                        root.fileIconColor(modelData.is_dir, modelData.ext).r,
                                        root.fileIconColor(modelData.is_dir, modelData.ext).g,
                                        root.fileIconColor(modelData.is_dir, modelData.ext).b,
                                        0.14
                                    )
                                    Image {
                                        visible: fileRow.isImage
                                        anchors.fill: parent
                                        source: fileRow.isImage ? Daemon.driveItemUrl(modelData.rel_path) : ""
                                        sourceSize: Qt.size(64, 64)
                                        fillMode: Image.PreserveAspectCrop
                                        asynchronous: true
                                        smooth: true
                                    }
                                    Text {
                                        visible: !fileRow.isImage
                                        anchors.centerIn: parent
                                        text: root.fileIconGlyph(modelData.is_dir, modelData.ext)
                                        color: root.fileIconColor(modelData.is_dir, modelData.ext)
                                        font.pixelSize: 14
                                    }
                                }

                                // Full-width Name + subtle pending-sync amber indicator (zero premature truncation!)
                                RowLayout {
                                    Layout.fillWidth: true
                                    Layout.minimumWidth: 80
                                    spacing: 8
                                    Text {
                                        id: rowNameText
                                        text: modelData.name
                                        color: Theme.foreground
                                        font.pixelSize: 14
                                        font.weight: modelData.is_dir ? Font.Medium : Font.Normal
                                        elide: Text.ElideMiddle
                                        Layout.fillWidth: true
                                        Layout.minimumWidth: 0
                                    }
                                    Rectangle {
                                        id: rowPendingDot
                                        visible: fileRow.itemPending
                                        Layout.preferredWidth: 6
                                        Layout.preferredHeight: 6
                                        implicitWidth: 6
                                        implicitHeight: 6
                                        radius: 3
                                        color: root.amberColor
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
                                }

                                // Modified Date
                                Text {
                                    visible: !mainStack.hideModifiedCol
                                    text: Daemon.formatDate(modelData.mtime_ms)
                                    color: Theme.muted
                                    font.pixelSize: 13
                                    Layout.preferredWidth: 130
                                }

                                // Size (full recursive byte size for folders & byte size for files)
                                Item {
                                    Layout.preferredWidth: mainStack.hideModifiedCol ? 78 : 96
                                    Layout.fillHeight: true
                                    Text {
                                        anchors.verticalCenter: parent.verticalCenter
                                        width: parent.width
                                        text: root.formatEntrySize(modelData)
                                        color: Theme.muted
                                        font.pixelSize: 13
                                        elide: Text.ElideRight
                                    }
                                    MouseArea {
                                        id: sizeHoverArea
                                        anchors.fill: parent
                                        hoverEnabled: true
                                        acceptedButtons: Qt.NoButton
                                    }
                                    ToolTip.visible: modelData.is_dir && sizeHoverArea.containsMouse
                                    ToolTip.delay: 200
                                    ToolTip.text: root.formatFolderTooltip(modelData)
                                }

                                // Hover-only row actions: Rename, Move, Open Externally (files only), Delete
                                RowLayout {
                                    Layout.preferredWidth: 136
                                    spacing: 2
                                    opacity: fileRow.rowHovered ? 1.0 : 0.0
                                    Behavior on opacity { NumberAnimation { duration: 110 } }

                                    ActionBtn {
                                        id: renameBtn
                                        subtle: true
                                        text: "✎"
                                        implicitWidth: 32
                                        ToolTip.visible: hovered
                                        ToolTip.text: "Rename (F2)"
                                        onClicked: root.startRename(modelData)
                                    }
                                    ActionBtn {
                                        id: moveBtn
                                        subtle: true
                                        text: "↳"
                                        implicitWidth: 32
                                        ToolTip.visible: hovered
                                        ToolTip.text: "Move to folder…"
                                        onClicked: root.startMove(modelData)
                                    }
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
                                        ToolTip.text: "Move to Trash (Del)"
                                        onClicked: root.startDelete(modelData)
                                    }
                                }
                            }

                            ToolTip.visible: rowNameText.truncated && fileRow.rowHovered && !renameBtn.hovered && !moveBtn.hovered && !delBtn.hovered && !(openBtn.visible && openBtn.hovered) && !sizeHoverArea.containsMouse
                            ToolTip.delay: 420
                            ToolTip.text: modelData.name
                        }
                    }

                    // Subtle drag-and-drop highlight overlay
                    Rectangle {
                        visible: dropArea.containsDrag
                        anchors.fill: parent
                        anchors.margins: 16
                        radius: 14
                        color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.12)
                        border.width: 2
                        border.color: Theme.accent
                        Text {
                            anchors.centerIn: parent
                            text: "Drop to add to " + (Daemon.currentPath.length ? Daemon.currentPath : "My Files")
                            color: Theme.accent
                            font.pixelSize: 16
                            font.weight: Font.DemiBold
                        }
                    }
                }
            }

            // =================================================================
            // TAB 1: PAIRING (HOME WI-FI + DIRECT CONNECT QR)
            // =================================================================
            ScrollView {
                id: pairingScroll
                clip: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: pairingScroll.availableWidth
                    spacing: 16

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

                    // Incoming 1-Tap Pairing Approval Banner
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

                    // HERO CARD: Paired Devices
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
                                    text: "Encrypted · Noise v2"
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
                                                        text: "Nearby"
                                                        color: Theme.success
                                                        font.pixelSize: 10
                                                        font.weight: Font.DemiBold
                                                    }
                                                }
                                                Item { Layout.fillWidth: true }
                                            }
                                            Text {
                                                text: livePeer
                                                      ? (livePeer.via_wifi_direct ? "Direct connection · " : "Home Wi-Fi · ") + livePeer.ip
                                                      : (modelData.last_addr ? "Last seen at " + modelData.last_addr.split(":")[0] : "Paired · Ready to sync")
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

                    // Discoverable on Wi-Fi Card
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

                    // Nearby on Wi-Fi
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
                                    Rectangle { width: 8; height: 8; radius: 4; color: Theme.success }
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

                    // Direct Connect (Away from Home)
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

                    // Optional Manual IP fallback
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

            // =================================================================
            // TAB 2: TRASH (DEDICATED RECOVERY WORKSPACE)
            // =================================================================
            ColumnLayout {
                spacing: 0

                Rectangle {
                    Layout.fillWidth: true
                    height: 60
                    color: Theme.background
                    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border }
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.pageMargin
                        anchors.rightMargin: root.pageMargin
                        spacing: 12
                        Text { text: "Trash"; color: Theme.foreground; font.pixelSize: 16; font.weight: Font.DemiBold }
                        Text {
                            visible: Daemon.trash.length > 0
                            text: Daemon.trash.length + (Daemon.trash.length === 1 ? " item" : " items")
                            color: Theme.muted
                            font.pixelSize: 12
                        }
                        Item { Layout.fillWidth: true }
                        ActionBtn {
                            visible: Daemon.trash.length > 0
                            danger: true
                            text: "Empty Trash"
                            onClicked: root.confirmEmptyTrash = true
                        }
                    }
                }

                Item {
                    Layout.fillWidth: true
                    Layout.fillHeight: true

                    ColumnLayout {
                        visible: Daemon.trash.length === 0
                        anchors.centerIn: parent
                        width: Math.min(360, parent.width - 48)
                        spacing: 8
                        TrashGlyph {
                            iconSize: 34
                            glyphColor: Theme.muted
                            opacity: 0.52
                            Layout.alignment: Qt.AlignHCenter
                            Layout.preferredWidth: 34
                            Layout.preferredHeight: 34
                        }
                        Text {
                            text: "Trash is empty"
                            color: Theme.foreground
                            font.pixelSize: 16
                            font.weight: Font.Medium
                            Layout.alignment: Qt.AlignHCenter
                        }
                        Text {
                            text: "Files deleted on this computer or synced devices land here safely so you can restore them anytime."
                            color: Theme.muted
                            font.pixelSize: 13
                            wrapMode: Text.Wrap
                            horizontalAlignment: Text.AlignHCenter
                            Layout.fillWidth: true
                        }
                    }

                    ListView {
                        visible: Daemon.trash.length > 0
                        anchors.fill: parent
                        clip: true
                        model: Daemon.trash
                        ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

                        delegate: Rectangle {
                            required property var modelData
                            width: ListView.view.width
                            height: 54
                            color: trashRowHover.hovered ? Theme.surfaceAlt : "transparent"
                            HoverHandler { id: trashRowHover }
                            Rectangle {
                                anchors.bottom: parent.bottom
                                anchors.left: parent.left
                                anchors.right: parent.right
                                anchors.leftMargin: root.pageMargin
                                anchors.rightMargin: root.pageMargin
                                height: 1
                                color: Theme.border
                                opacity: 0.35
                            }
                            RowLayout {
                                anchors.fill: parent
                                anchors.leftMargin: root.pageMargin + 4
                                anchors.rightMargin: root.pageMargin + 4
                                spacing: 12
                                ColumnLayout {
                                    Layout.fillWidth: true
                                    spacing: 2
                                    Text {
                                        text: modelData.original_rel_path
                                        color: Theme.foreground
                                        font.pixelSize: 14
                                        elide: Text.ElideMiddle
                                        Layout.fillWidth: true
                                    }
                                    Text {
                                        text: Daemon.formatBytes(modelData.size)
                                        color: Theme.muted
                                        font.pixelSize: 12
                                    }
                                }
                                ActionBtn {
                                    text: "Restore"
                                    primary: true
                                    onClicked: Daemon.restoreTrash(modelData.folder_id, modelData.trash_id)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // =========================================================================
    // SETTINGS MODAL SHEET (Appearance · Vault · Recent Activity · About)
    // =========================================================================
    Rectangle {
        id: settingsOverlay
        visible: root.showSettingsModal
        anchors.fill: parent
        color: Qt.rgba(0, 0, 0, 0.58)
        focus: visible
        z: 45
        Keys.onEscapePressed: root.showSettingsModal = false

        MouseArea {
            anchors.fill: parent
            onClicked: root.showSettingsModal = false
        }

        CleanCard {
            anchors.centerIn: parent
            width: Math.min(540, root.width - 48)
            height: Math.min(640, root.height - 56)
            radius: 14
            clip: true

            MouseArea { anchors.fill: parent; onClicked: {} }

            ColumnLayout {
                anchors.fill: parent
                spacing: 0

                // Settings Modal Header
                RowLayout {
                    Layout.fillWidth: true
                    Layout.leftMargin: 22
                    Layout.rightMargin: 14
                    Layout.topMargin: 16
                    Layout.bottomMargin: 14
                    Text {
                        text: "Settings"
                        color: Theme.foreground
                        font.pixelSize: 18
                        font.weight: Font.DemiBold
                        Layout.fillWidth: true
                    }
                    ActionBtn {
                        subtle: true
                        text: "×"
                        implicitWidth: 32
                        onClicked: root.showSettingsModal = false
                    }
                }
                Rectangle { Layout.fillWidth: true; height: 1; color: Theme.border }

                ScrollView {
                    id: settingsScroll
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    contentWidth: availableWidth

                    ColumnLayout {
                        width: settingsScroll.availableWidth
                        spacing: 16

                        Item { height: 2 }

                        // 1. APPEARANCE
                        ColumnLayout {
                            Layout.fillWidth: true
                            Layout.leftMargin: 22
                            Layout.rightMargin: 22
                            spacing: 8
                            Text { text: "APPEARANCE"; color: Theme.muted; font.pixelSize: 11; font.weight: Font.DemiBold }
                            Rectangle {
                                Layout.fillWidth: true
                                height: 42
                                radius: 11
                                color: Theme.background
                                border.width: 1
                                border.color: Theme.border
                                RowLayout {
                                    anchors.fill: parent
                                    anchors.margins: 4
                                    spacing: 4
                                    Repeater {
                                        model: [
                                            { key: "system", label: "System" },
                                            { key: "dark", label: "Dark" },
                                            { key: "light", label: "Light" }
                                        ]
                                        delegate: Rectangle {
                                            required property var modelData
                                            readonly property bool active: Theme.themeMode === modelData.key
                                            Layout.fillWidth: true
                                            Layout.fillHeight: true
                                            radius: 8
                                            color: active ? Theme.accent : (segHover.containsMouse ? Theme.surfaceAlt : "transparent")
                                            Text {
                                                anchors.centerIn: parent
                                                text: modelData.label
                                                color: active ? Theme.onAccent : Theme.muted
                                                font.pixelSize: 13
                                                font.weight: active ? Font.DemiBold : Font.Medium
                                            }
                                            MouseArea {
                                                id: segHover
                                                anchors.fill: parent
                                                hoverEnabled: true
                                                cursorShape: Qt.PointingHandCursor
                                                onClicked: Theme.setThemeMode(modelData.key)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Rectangle { Layout.fillWidth: true; Layout.leftMargin: 22; Layout.rightMargin: 22; height: 1; color: Theme.border }

                        // 2. VAULT & DEVICE
                        ColumnLayout {
                            Layout.fillWidth: true
                            Layout.leftMargin: 22
                            Layout.rightMargin: 22
                            spacing: 8
                            Text { text: "VAULT & DEVICE"; color: Theme.muted; font.pixelSize: 11; font.weight: Font.DemiBold }
                            Rectangle {
                                Layout.fillWidth: true
                                implicitHeight: vaultMetaCol.implicitHeight + 24
                                radius: 12
                                color: Theme.background
                                border.width: 1
                                border.color: Theme.border
                                ColumnLayout {
                                    id: vaultMetaCol
                                    anchors.fill: parent
                                    anchors.margins: 12
                                    spacing: 8
                                    RowLayout {
                                        Layout.fillWidth: true
                                        Text { text: "Vault folder"; color: Theme.muted; font.pixelSize: 12 }
                                        Item { Layout.fillWidth: true }
                                        Text {
                                            text: Daemon.vaultRoot || "~/Valise"
                                            color: Theme.foreground
                                            font.family: "monospace"
                                            font.pixelSize: 11
                                            elide: Text.ElideMiddle
                                        }
                                        ActionBtn {
                                            subtle: true
                                            text: "Open"
                                            onClicked: Daemon.openVaultFolder()
                                        }
                                    }
                                    Rectangle { Layout.fillWidth: true; height: 1; color: Theme.border; opacity: 0.6 }
                                    RowLayout {
                                        Layout.fillWidth: true
                                        Text { text: "Device ID"; color: Theme.muted; font.pixelSize: 12 }
                                        Item { Layout.fillWidth: true }
                                        Text {
                                            text: Daemon.formattedId
                                            color: Theme.accent
                                            font.family: "monospace"
                                            font.pixelSize: 11
                                        }
                                        ActionBtn {
                                            subtle: true
                                            text: "Copy"
                                            onClicked: Daemon.copyText(Daemon.formattedId)
                                        }
                                    }
                                    Rectangle { Layout.fillWidth: true; height: 1; color: Theme.border; opacity: 0.6 }
                                    RowLayout {
                                        Layout.fillWidth: true
                                        Text {
                                            text: root.totalVaultFiles() + " files · " + Daemon.formatBytes(root.totalVaultBytes())
                                            color: Theme.muted
                                            font.pixelSize: 12
                                        }
                                        Item { Layout.fillWidth: true }
                                        ActionBtn {
                                            text: "Check Sync"
                                            onClicked: Daemon.syncNow()
                                        }
                                    }
                                }
                            }
                        }

                        // 3. RECENT ACTIVITY
                        ColumnLayout {
                            visible: Daemon.events.length > 0
                            Layout.fillWidth: true
                            Layout.leftMargin: 22
                            Layout.rightMargin: 22
                            spacing: 8
                            Rectangle { Layout.fillWidth: true; height: 1; color: Theme.border; Layout.bottomMargin: 8 }
                            Text { text: "RECENT ACTIVITY"; color: Theme.muted; font.pixelSize: 11; font.weight: Font.DemiBold }
                            Rectangle {
                                Layout.fillWidth: true
                                implicitHeight: actListCol.implicitHeight + 20
                                radius: 12
                                color: Theme.background
                                border.width: 1
                                border.color: Theme.border
                                ColumnLayout {
                                    id: actListCol
                                    anchors.fill: parent
                                    anchors.margins: 10
                                    spacing: 5
                                    Repeater {
                                        model: Daemon.events.slice(0, 8)
                                        delegate: Text {
                                            required property var modelData
                                            text: modelData.message || ""
                                            color: Theme.muted
                                            font.pixelSize: 12
                                            elide: Text.ElideRight
                                            Layout.fillWidth: true
                                        }
                                    }
                                }
                            }
                        }

                        Rectangle { Layout.fillWidth: true; Layout.leftMargin: 22; Layout.rightMargin: 22; height: 1; color: Theme.border }

                        // 4. ABOUT — Studio Card
                        ColumnLayout {
                            Layout.fillWidth: true
                            Layout.leftMargin: 22
                            Layout.rightMargin: 22
                            spacing: 8
                            Text { text: "ABOUT"; color: Theme.muted; font.pixelSize: 11; font.weight: Font.DemiBold }
                            Rectangle {
                                Layout.fillWidth: true
                                implicitHeight: aboutCardCol.implicitHeight + 32
                                radius: 13
                                color: Theme.background
                                border.width: 1
                                border.color: Theme.border
                                ColumnLayout {
                                    id: aboutCardCol
                                    anchors.fill: parent
                                    anchors.margins: 16
                                    spacing: 11

                                    RowLayout {
                                        Layout.fillWidth: true
                                        spacing: 12
                                        Rectangle {
                                            width: 44; height: 44; radius: 11
                                            color: Theme.surface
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
                                                Text { text: "Valise"; color: Theme.foreground; font.pixelSize: 17; font.weight: Font.DemiBold }
                                                Rectangle {
                                                    radius: 6
                                                    color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                                                    border.width: 1
                                                    border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.38)
                                                    implicitWidth: verLbl.implicitWidth + 14
                                                    implicitHeight: 20
                                                    Text {
                                                        id: verLbl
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
                                        font.pixelSize: 12
                                    }

                                    Rectangle { Layout.fillWidth: true; height: 1; color: Theme.border }

                                    RowLayout {
                                        Layout.fillWidth: true
                                        Text { text: "Developed by"; color: Theme.muted; font.pixelSize: 12 }
                                        Item { Layout.fillWidth: true }
                                        Text {
                                            text: "z1d0v ›"
                                            color: Theme.accent
                                            font.pixelSize: 12
                                            font.weight: Font.DemiBold
                                            MouseArea {
                                                anchors.fill: parent
                                                cursorShape: Qt.PointingHandCursor
                                                onClicked: Qt.openUrlExternally("https://github.com/z1d0v")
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
                                        Text { text: "Protocol v3 · ECDSA P-256 · AES-256-GCM"; color: Theme.foreground; font.family: "monospace"; font.pixelSize: 11 }
                                    }
                                    RowLayout {
                                        Layout.fillWidth: true
                                        Text { text: "License"; color: Theme.muted; font.pixelSize: 12 }
                                        Item { Layout.fillWidth: true }
                                        Text { text: "MIT"; color: Theme.foreground; font.family: "monospace"; font.pixelSize: 11 }
                                    }
                                }
                            }
                        }

                        Item { height: 22 }
                    }
                }
            }
        }
    }

    // === IN-APP OBSIDIAN IMAGE LIGHTBOX ===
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
                ActionBtn { text: "← Back"; onClicked: root.previewImageRel = "" }
                Text {
                    text: root.previewImageName
                    color: Theme.foreground
                    font.pixelSize: 15
                    font.weight: Font.Medium
                    elide: Text.ElideMiddle
                    Layout.fillWidth: true
                }
                ActionBtn { text: "Open externally"; onClicked: Daemon.openDriveItem(root.previewImageRel) }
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

    // === RENAME MODAL ===
    Rectangle {
        id: renameOverlay
        visible: root.renamingRelPath.length > 0
        anchors.fill: parent
        color: Qt.rgba(0, 0, 0, 0.60)
        z: 60
        Keys.onEscapePressed: root.renamingRelPath = ""

        MouseArea { anchors.fill: parent; onClicked: root.renamingRelPath = "" }

        CleanCard {
            anchors.centerIn: parent
            width: Math.min(400, root.width - 64)
            implicitHeight: renCol.implicitHeight + 40
            MouseArea { anchors.fill: parent; onClicked: {} }

            ColumnLayout {
                id: renCol
                anchors.fill: parent
                anchors.margins: 20
                spacing: 14
                Text {
                    text: root.renamingIsDir ? "Rename folder" : "Rename file"
                    color: Theme.foreground
                    font.pixelSize: 16
                    font.weight: Font.DemiBold
                }
                TextField {
                    id: renameInput
                    Layout.fillWidth: true
                    implicitHeight: 36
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
                    Keys.onEscapePressed: root.renamingRelPath = ""
                    onAccepted: {
                        const clean = text.trim();
                        if (clean.length > 0 && clean !== root.renamingOriginalName) {
                            Daemon.renameFile(root.renamingRelPath, clean);
                        }
                        root.renamingRelPath = "";
                    }
                }
                RowLayout {
                    Layout.fillWidth: true
                    spacing: 10
                    Item { Layout.fillWidth: true }
                    ActionBtn { text: "Cancel"; onClicked: root.renamingRelPath = "" }
                    ActionBtn {
                        text: "Rename"
                        primary: true
                        enabled: renameInput.text.trim().length > 0 && renameInput.text.trim() !== root.renamingOriginalName
                        onClicked: {
                            const clean = renameInput.text.trim();
                            const rel = root.renamingRelPath;
                            root.renamingRelPath = "";
                            Daemon.renameFile(rel, clean);
                        }
                    }
                }
            }
        }
    }

    // === MOVE TO FOLDER MODAL (Supports single & multi-select + keyboard navigation) ===
    Rectangle {
        id: moveOverlay
        visible: root.movingItems.length > 0
        anchors.fill: parent
        color: Qt.rgba(0, 0, 0, 0.60)
        focus: visible
        z: 60

        property int focusIdx: 0
        readonly property var availableMoveTargets: {
            const items = root.movingItems || [];
            let blockedDirs = [];
            for (let k = 0; k < items.length; k++) {
                if (items[k].is_dir) blockedDirs.push(items[k].rel_path);
            }
            let out = [];
            for (let i = 0; i < Daemon.allFolders.length; i++) {
                const d = Daemon.allFolders[i];
                let blocked = false;
                for (let b = 0; b < blockedDirs.length; b++) {
                    if (d === blockedDirs[b] || d.indexOf(blockedDirs[b] + "/") === 0) {
                        blocked = true;
                        break;
                    }
                }
                if (!blocked) out.push(d);
            }
            return out;
        }

        function confirmMoveTo(targetDir) {
            const items = root.movingItems || [];
            let paths = [];
            for (let i = 0; i < items.length; i++) paths.push(items[i].rel_path);
            root.movingItems = [];
            root.clearSelection(false);
            if (paths.length > 0) Daemon.moveFiles(paths, targetDir);
        }

        Keys.onEscapePressed: root.movingItems = []
        Keys.onPressed: function(ev) {
            const list = moveOverlay.availableMoveTargets || [];
            if (list.length === 0) return;
            if (ev.key === Qt.Key_Down) {
                moveOverlay.focusIdx = Math.min(list.length - 1, moveOverlay.focusIdx + 1);
                moveTargetList.positionViewAtIndex(moveOverlay.focusIdx, ListView.Contain);
                ev.accepted = true;
            } else if (ev.key === Qt.Key_Up) {
                moveOverlay.focusIdx = Math.max(0, moveOverlay.focusIdx - 1);
                moveTargetList.positionViewAtIndex(moveOverlay.focusIdx, ListView.Contain);
                ev.accepted = true;
            } else if (ev.key === Qt.Key_Return || ev.key === Qt.Key_Enter) {
                const idx = Math.max(0, Math.min(list.length - 1, moveOverlay.focusIdx));
                moveOverlay.confirmMoveTo(list[idx]);
                ev.accepted = true;
            }
        }

        MouseArea { anchors.fill: parent; onClicked: root.movingItems = [] }

        CleanCard {
            anchors.centerIn: parent
            width: Math.min(440, root.width - 64)
            height: Math.min(420, root.height - 96)
            clip: true
            MouseArea { anchors.fill: parent; onClicked: {} }

            ColumnLayout {
                anchors.fill: parent
                anchors.margins: 20
                spacing: 12
                Text {
                    text: root.movingItems.length === 1
                          ? ("Move \"" + root.movingItems[0].name + "\" to…")
                          : ("Move " + root.movingItems.length + " items to…")
                    color: Theme.foreground
                    font.pixelSize: 15
                    font.weight: Font.DemiBold
                    elide: Text.ElideMiddle
                    Layout.fillWidth: true
                }
                ListView {
                    id: moveTargetList
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    model: moveOverlay.availableMoveTargets
                    ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }
                    delegate: Rectangle {
                        required property int index
                        required property string modelData
                        readonly property bool isCurr: moveOverlay.focusIdx === index
                        width: ListView.view.width
                        height: 40
                        radius: 8
                        color: isCurr
                               ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.16)
                               : (mvRowHover.containsMouse ? Theme.surfaceAlt : "transparent")
                        border.width: isCurr ? 1 : 0
                        border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.45)
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: 10
                            anchors.rightMargin: 10
                            spacing: 10
                            Text { text: "▣"; color: Theme.accent; font.pixelSize: 14 }
                            Text {
                                text: modelData.length === 0 ? "My Files (Root)" : modelData.replace(/\//g, " / ")
                                color: Theme.foreground
                                font.pixelSize: 13
                                elide: Text.ElideMiddle
                                Layout.fillWidth: true
                            }
                        }
                        MouseArea {
                            id: mvRowHover
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onEntered: moveOverlay.focusIdx = index
                            onClicked: moveOverlay.confirmMoveTo(modelData)
                        }
                    }
                }
                RowLayout {
                    Layout.fillWidth: true
                    Item { Layout.fillWidth: true }
                    ActionBtn { text: "Cancel"; onClicked: root.movingItems = [] }
                }
            }
        }
    }

    // === DELETE CONFIRMATION MODAL (Supports single & multi-select) ===
    Rectangle {
        id: deleteConfirmOverlay
        visible: root.pendingDeleteItems.length > 0
        anchors.fill: parent
        color: Qt.rgba(0, 0, 0, 0.62)
        focus: visible
        z: 65

        function confirmDelete() {
            const items = root.pendingDeleteItems || [];
            let paths = [];
            for (let i = 0; i < items.length; i++) paths.push(items[i].rel_path);
            root.pendingDeleteItems = [];
            root.clearSelection(false);
            if (paths.length > 0) Daemon.deleteFiles(paths);
        }

        Keys.onEscapePressed: root.pendingDeleteItems = []
        Keys.onReturnPressed: deleteConfirmOverlay.confirmDelete()
        Keys.onEnterPressed: deleteConfirmOverlay.confirmDelete()

        MouseArea { anchors.fill: parent; onClicked: root.pendingDeleteItems = [] }

        CleanCard {
            anchors.centerIn: parent
            width: Math.min(440, root.width - 64)
            implicitHeight: delDialogCol.implicitHeight + 40
            border.color: Qt.rgba(Theme.danger.r, Theme.danger.g, Theme.danger.b, 0.45)
            MouseArea { anchors.fill: parent; onClicked: {} }

            ColumnLayout {
                id: delDialogCol
                anchors.fill: parent
                anchors.margins: 20
                spacing: 14

                Text {
                    text: root.pendingDeleteItems.length === 1
                          ? (root.pendingDeleteItems[0].is_dir ? "Delete folder?" : "Delete file?")
                          : ("Delete " + root.pendingDeleteItems.length + " items?")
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
                        spacing: 4
                        Repeater {
                            model: root.pendingDeleteItems.slice(0, 5)
                            delegate: ColumnLayout {
                                required property var modelData
                                Layout.fillWidth: true
                                spacing: 1
                                Text {
                                    text: modelData.name
                                    color: Theme.foreground
                                    font.pixelSize: 13
                                    font.weight: Font.Medium
                                    elide: Text.ElideMiddle
                                    Layout.fillWidth: true
                                }
                                Text {
                                    visible: root.pendingDeleteItems.length === 1 && modelData.rel_path !== modelData.name
                                    text: modelData.rel_path
                                    color: Theme.muted
                                    font.pixelSize: 11
                                    elide: Text.ElideMiddle
                                    Layout.fillWidth: true
                                }
                            }
                        }
                        Text {
                            visible: root.pendingDeleteItems.length > 5
                            text: "+ " + (root.pendingDeleteItems.length - 5) + " more"
                            color: Theme.muted
                            font.pixelSize: 12
                            font.weight: Font.Medium
                        }
                    }
                }

                Text {
                    text: root.pendingDeleteItems.length === 1
                          ? (root.pendingDeleteItems[0].is_dir
                             ? "This will remove the folder and move any files inside to Trash across your synced devices."
                             : "This will move the file to Trash across your synced devices. You can restore it from Trash.")
                          : ("This will move these " + root.pendingDeleteItems.length + " items to Trash across your synced devices. You can restore files from Trash anytime.")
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
                    ActionBtn { text: "Cancel"; onClicked: root.pendingDeleteItems = [] }
                    ActionBtn {
                        text: "Move to Trash"
                        dangerSolid: true
                        onClicked: deleteConfirmOverlay.confirmDelete()
                    }
                }
            }
        }
    }

    // === NATIVE THEME-MATCHED INCLUDE FOLDER MODAL ===
    // Single-click or Up/Down selects a subfolder; double-click or Right (or ›) opens inside it.
    // The primary button ALWAYS names the exact target folder so parent-folder mistakes are impossible.
    Rectangle {
        id: folderPickerOverlay
        visible: root.showFolderPicker
        anchors.fill: parent
        color: Qt.rgba(0, 0, 0, 0.62)
        focus: visible
        z: 62
        Keys.onEscapePressed: root.showFolderPicker = false
        Keys.onPressed: function(ev) {
            const typingFilter = activeFocusItem instanceof TextInput;
            const list = root.filteredPickerSubdirs || [];
            if (ev.key === Qt.Key_Down) {
                if (list.length > 0) {
                    if (typingFilter) folderPickerOverlay.forceActiveFocus();
                    let cur = -1;
                    for (let i = 0; i < list.length; i++) {
                        if (list[i].path === root.pickerSelectedPath) { cur = i; break; }
                    }
                    const next = Math.min(list.length - 1, cur + 1);
                    root.pickerSelectedPath = list[next].path;
                    pickerListView.positionViewAtIndex(next, ListView.Contain);
                }
                ev.accepted = true;
            } else if (ev.key === Qt.Key_Up && !typingFilter) {
                if (list.length > 0) {
                    let cur = list.length;
                    for (let i = 0; i < list.length; i++) {
                        if (list[i].path === root.pickerSelectedPath) { cur = i; break; }
                    }
                    const prev = Math.max(0, cur - 1);
                    root.pickerSelectedPath = list[prev].path;
                    pickerListView.positionViewAtIndex(prev, ListView.Contain);
                }
                ev.accepted = true;
            } else if (ev.key === Qt.Key_Right && !typingFilter) {
                if (root.pickerSelectedPath.length > 0) {
                    root.navigatePicker(root.pickerSelectedPath);
                }
                ev.accepted = true;
            } else if ((ev.key === Qt.Key_Backspace || ev.key === Qt.Key_Left) && !typingFilter) {
                const up = Daemon.parentDir(root.pickerDir);
                if (up && up !== root.pickerDir) root.navigatePicker(up);
                ev.accepted = true;
            } else if ((ev.key === Qt.Key_Return || ev.key === Qt.Key_Enter) && !typingFilter) {
                if (root.pickerTargetPath.length > 0) {
                    const chosen = root.pickerTargetPath;
                    root.showFolderPicker = false;
                    Daemon.importFolderPath(chosen);
                }
                ev.accepted = true;
            }
        }
        MouseArea { anchors.fill: parent; onClicked: root.showFolderPicker = false }

        CleanCard {
            anchors.centerIn: parent
            width: Math.min(700, root.width - 48)
            height: Math.min(520, root.height - 56)
            border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.42)
            MouseArea { anchors.fill: parent; onClicked: {} }

            ColumnLayout {
                anchors.fill: parent
                anchors.margins: 18
                spacing: 12

                // Title & current path header
                RowLayout {
                    Layout.fillWidth: true
                    spacing: 10
                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 2
                        Text {
                            text: "Include Folder in Valise"
                            color: Theme.foreground
                            font.pixelSize: 16
                            font.weight: Font.DemiBold
                        }
                        Text {
                            text: "Click or ↑↓ to select · Double-click or → to open inside · Enter to include."
                            color: Theme.muted
                            font.pixelSize: 12
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }
                    }
                    ActionBtn {
                        subtle: true
                        text: "✕"
                        implicitWidth: 32
                        onClicked: root.showFolderPicker = false
                    }
                }

                // Navigation & live filter bar
                RowLayout {
                    Layout.fillWidth: true
                    spacing: 8

                    ActionBtn {
                        subtle: true
                        text: "↑ Up"
                        enabled: root.pickerDir !== "/" && Daemon.parentDir(root.pickerDir) !== root.pickerDir
                        onClicked: root.navigatePicker(Daemon.parentDir(root.pickerDir))
                    }

                    Rectangle {
                        Layout.fillWidth: true
                        height: 32
                        radius: 8
                        color: Theme.background
                        border.width: 1
                        border.color: Theme.border
                        Text {
                            anchors.fill: parent
                            anchors.leftMargin: 10
                            anchors.rightMargin: 10
                            verticalAlignment: Text.AlignVCenter
                            text: root.prettyLocalPath(root.pickerDir)
                            color: Theme.foreground
                            font.pixelSize: 12
                            font.family: "monospace"
                            elide: Text.ElideMiddle
                        }
                    }

                    TextField {
                        id: pickerFilterInput
                        Layout.preferredWidth: 160
                        implicitHeight: 32
                        placeholderText: "Filter…"
                        text: root.pickerFilter
                        onTextChanged: root.pickerFilter = text
                        Keys.onEscapePressed: {
                            if (text.length > 0) text = "";
                            else root.showFolderPicker = false;
                        }
                        color: Theme.foreground
                        placeholderTextColor: Theme.muted
                        font.pixelSize: 12
                        leftPadding: 10
                        rightPadding: 10
                        background: Rectangle {
                            radius: 8
                            color: Theme.background
                            border.width: 1
                            border.color: parent.activeFocus ? Theme.accent : Theme.border
                        }
                    }

                    ActionBtn {
                        subtle: true
                        text: root.pickerShowHidden ? "Hidden: On" : "Hidden"
                        onClicked: {
                            root.pickerShowHidden = !root.pickerShowHidden;
                            root.pickerSubdirs = Daemon.listLocalSubdirs(root.pickerDir, root.pickerShowHidden);
                        }
                    }
                }

                // Split pane: Quick Places rail + Subfolders list
                RowLayout {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    spacing: 12

                    // Quick Places
                    Rectangle {
                        Layout.preferredWidth: 154
                        Layout.fillHeight: true
                        radius: 10
                        color: Theme.background
                        border.width: 1
                        border.color: Theme.border
                        clip: true

                        ListView {
                            anchors.fill: parent
                            anchors.margins: 6
                            spacing: 2
                            model: root.pickerPlaces
                            delegate: Rectangle {
                                required property var modelData
                                readonly property bool activePlace: root.pickerDir === modelData.path
                                width: ListView.view.width
                                height: 32
                                radius: 7
                                color: activePlace
                                       ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.16)
                                       : (plMa.containsMouse ? Theme.surfaceAlt : "transparent")
                                RowLayout {
                                    anchors.fill: parent
                                    anchors.leftMargin: 10
                                    anchors.rightMargin: 8
                                    spacing: 7
                                    Text {
                                        text: "▣"
                                        color: activePlace ? Theme.accent : Theme.muted
                                        font.pixelSize: 12
                                    }
                                    Text {
                                        text: modelData.label
                                        color: activePlace ? Theme.foreground : Theme.muted
                                        font.pixelSize: 12
                                        font.weight: activePlace ? Font.DemiBold : Font.Normal
                                        elide: Text.ElideRight
                                        Layout.fillWidth: true
                                    }
                                }
                                MouseArea {
                                    id: plMa
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.navigatePicker(modelData.path)
                                }
                            }
                        }
                    }

                    // Subfolder browser
                    Rectangle {
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        radius: 10
                        color: Theme.background
                        border.width: 1
                        border.color: Theme.border
                        clip: true

                        ListView {
                            id: pickerListView
                            anchors.fill: parent
                            anchors.margins: 6
                            spacing: 2
                            model: root.filteredPickerSubdirs
                            delegate: Rectangle {
                                required property var modelData
                                readonly property bool isSel: root.pickerSelectedPath === modelData.path
                                width: ListView.view.width
                                height: 38
                                radius: 8
                                color: isSel
                                       ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.18)
                                       : (dirMa.containsMouse ? Theme.surfaceAlt : "transparent")
                                border.width: isSel ? 1 : 0
                                border.color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.55)

                                RowLayout {
                                    anchors.fill: parent
                                    anchors.leftMargin: 10
                                    anchors.rightMargin: 8
                                    spacing: 9

                                    Text {
                                        text: isSel ? "✓" : "▣"
                                        color: Theme.accent
                                        font.pixelSize: 13
                                        font.weight: isSel ? Font.Bold : Font.Normal
                                    }

                                    Text {
                                        text: modelData.name
                                        color: Theme.foreground
                                        font.pixelSize: 13
                                        font.weight: isSel ? Font.DemiBold : Font.Normal
                                        elide: Text.ElideRight
                                        Layout.fillWidth: true
                                    }

                                    // Explicit open-folder chevron button (always enters folder cleanly)
                                    Rectangle {
                                        visible: !!modelData.has_subdirs
                                        Layout.preferredWidth: 26
                                        Layout.preferredHeight: 26
                                        implicitWidth: 26
                                        implicitHeight: 26
                                        radius: 6
                                        color: openSubMa.containsMouse ? Theme.surface : "transparent"
                                        Text {
                                            anchors.centerIn: parent
                                            text: "›"
                                            color: openSubMa.containsMouse ? Theme.foreground : Theme.muted
                                            font.pixelSize: 16
                                        }
                                        MouseArea {
                                            id: openSubMa
                                            anchors.fill: parent
                                            hoverEnabled: true
                                            cursorShape: Qt.PointingHandCursor
                                            onClicked: root.navigatePicker(modelData.path)
                                        }
                                    }
                                }

                                MouseArea {
                                    id: dirMa
                                    anchors.fill: parent
                                    anchors.rightMargin: modelData.has_subdirs ? 34 : 0
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: {
                                        root.pickerSelectedPath = (root.pickerSelectedPath === modelData.path)
                                                                  ? ""
                                                                  : modelData.path;
                                    }
                                    onDoubleClicked: root.navigatePicker(modelData.path)
                                }
                            }
                        }

                        // Empty state when folder has no subfolders
                        ColumnLayout {
                            visible: root.filteredPickerSubdirs.length === 0
                            anchors.centerIn: parent
                            spacing: 6
                            Text {
                                Layout.alignment: Qt.AlignHCenter
                                text: root.pickerFilter.length > 0 ? "No matching subfolders" : "No subfolders here"
                                color: Theme.muted
                                font.pixelSize: 13
                            }
                            Text {
                                visible: root.pickerFilter.length === 0
                                Layout.alignment: Qt.AlignHCenter
                                text: "Click the button below to include \"" + Daemon.dirBaseName(root.pickerDir) + "\"."
                                color: Theme.muted
                                opacity: 0.78
                                font.pixelSize: 12
                            }
                        }
                    }
                }

                // Unambiguous confirmation footer showing EXACT chosen folder & path
                Rectangle {
                    Layout.fillWidth: true
                    height: 1
                    color: Theme.border
                }

                RowLayout {
                    Layout.fillWidth: true
                    spacing: 12

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 1
                        Text {
                            text: root.pickerSelectedPath.length > 0 ? "Selected subfolder:" : "Current folder:"
                            color: Theme.muted
                            font.pixelSize: 11
                        }
                        Text {
                            text: root.prettyLocalPath(root.pickerTargetPath)
                            color: Theme.foreground
                            font.pixelSize: 12
                            font.family: "monospace"
                            elide: Text.ElideMiddle
                            Layout.fillWidth: true
                        }
                    }

                    ActionBtn {
                        text: "Cancel"
                        onClicked: root.showFolderPicker = false
                    }

                    ActionBtn {
                        primary: true
                        enabled: root.pickerTargetPath.length > 0
                        text: "Include \"" + Daemon.dirBaseName(root.pickerTargetPath) + "\""
                        onClicked: {
                            const chosen = root.pickerTargetPath;
                            root.showFolderPicker = false;
                            Daemon.importFolderPath(chosen);
                        }
                    }
                }
            }
        }
    }

    // === EMPTY TRASH CONFIRMATION MODAL ===
    Rectangle {
        visible: root.confirmEmptyTrash
        anchors.fill: parent
        color: Qt.rgba(0, 0, 0, 0.62)
        focus: visible
        z: 65
        Keys.onEscapePressed: root.confirmEmptyTrash = false
        MouseArea { anchors.fill: parent; onClicked: root.confirmEmptyTrash = false }

        CleanCard {
            anchors.centerIn: parent
            width: Math.min(400, root.width - 64)
            implicitHeight: etCol.implicitHeight + 40
            border.color: Qt.rgba(Theme.danger.r, Theme.danger.g, Theme.danger.b, 0.45)
            MouseArea { anchors.fill: parent; onClicked: {} }

            ColumnLayout {
                id: etCol
                anchors.fill: parent
                anchors.margins: 20
                spacing: 14
                Text { text: "Empty Trash?"; color: Theme.foreground; font.pixelSize: 16; font.weight: Font.DemiBold }
                Text {
                    text: "This permanently deletes all " + Daemon.trash.length + " items in Trash on this device and cannot be undone."
                    color: Theme.muted
                    font.pixelSize: 12
                    wrapMode: Text.Wrap
                    Layout.fillWidth: true
                }
                RowLayout {
                    Layout.fillWidth: true
                    spacing: 10
                    Item { Layout.fillWidth: true }
                    ActionBtn { text: "Cancel"; onClicked: root.confirmEmptyTrash = false }
                    ActionBtn {
                        text: "Empty Trash"
                        dangerSolid: true
                        onClicked: {
                            root.confirmEmptyTrash = false;
                            Daemon.emptyTrash("vault");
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
        z: 70
        Text {
            id: toastLbl
            anchors.centerIn: parent
            text: Daemon.toastMessage
            color: Theme.foreground
            font.pixelSize: 13
        }
    }
}
