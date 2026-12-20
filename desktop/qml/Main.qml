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
    title: Daemon.currentPath.length > 0 ? (Daemon.currentPath.split("/").pop() + " — Valise") : "Valise"
    color: Theme.background

    // Folio-style settle fade so Hyprland never flashes default geometry before tiling into place
    property bool settled: false
    property bool drawn: false
    onFrameSwapped: if (!drawn) { drawn = true; settleTimer.start(); }
    onWidthChanged: if (drawn) settled = true
    onHeightChanged: if (drawn) settled = true
    Timer { id: settleTimer; interval: 110; running: true; onTriggered: root.settled = true }

    readonly property bool compactRail: root.width < 760
    readonly property int pageMargin: compactRail ? 14 : 20
    readonly property color amberColor: Theme.isDark ? "#E59A38" : "#C87414"
    readonly property int uiRadius: Math.min(8, Math.max(4, Theme.radius))
    readonly property bool anyModalOpen: showSettingsModal
                                         || showHelpOverlay
                                         || showFolderPicker
                                         || quickLookIndex >= 0
                                         || pendingDeleteItems.length > 0
                                         || renamingRelPath.length > 0
                                         || movingItems.length > 0
                                         || confirmEmptyTrash
    readonly property bool typingInField: activeFocusItem instanceof TextInput

    // 0 = Vault, 1 = Pairing, 2 = Trash (Settings lives in the modal sheet)
    property int currentTab: 0
    property bool showSettingsModal: false
    property bool showHelpOverlay: false
    property bool showManualIp: false
    property bool showNewFolderBar: false
    property string sortField: "name" // "name" | "modified" | "size"
    property bool sortAsc: true

    // InputMode separation: pointer hover hides during keyboard nav, focus ring shows during keyboard nav
    property bool keyboardMode: false

    // Folio-style in-place PathBar search & instant type-to-filter
    property bool searchActive: false
    property bool filterMode: false // true = narrow current folder live; false = recursive search via daemon
    property string localFilter: ""

    // Multi-select & keyboard focus state (Vault view)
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
    readonly property double visibleTotalBytes: {
        const list = root.sortedFileEntries || [];
        let sum = 0;
        for (let i = 0; i < list.length; i++) sum += Number(list[i].size || 0);
        return sum;
    }
    readonly property string currentFolderDisplayName: {
        if (!Daemon.currentPath || Daemon.currentPath.length === 0) return "Vault";
        const parts = Daemon.currentPath.split("/");
        return parts[parts.length - 1] || "Vault";
    }

    // Quick Look state (Spacebar preview across non-dir files in current listing)
    property var quickLookFiles: []
    property int quickLookIndex: -1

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
        const raw = Daemon.fileEntries ? Daemon.fileEntries.slice() : [];
        const q = (root.filterMode ? root.localFilter : "").trim().toLowerCase();
        const list = q.length > 0
                     ? raw.filter(function(item) {
                           return String(item.name || "").toLowerCase().indexOf(q) >= 0;
                       })
                     : raw;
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

    function cycleSortOrder() {
        const order = ["name", "modified", "size"];
        const idx = order.indexOf(root.sortField);
        const next = order[(idx + 1) % order.length];
        root.sortField = next;
        root.sortAsc = (next === "name");
        const labels = {
            "name": "Sorted by name",
            "modified": "Newest first",
            "size": "Biggest first"
        };
        sortSaidBanner.say(labels[next] || "Sorted");
    }

    function isImageExt(ext) {
        return ["png", "jpg", "jpeg", "webp", "gif", "svg", "bmp"].indexOf((ext || "").toLowerCase()) >= 0;
    }

    function glyphForEntry(isDir, ext) {
        if (isDir) return "folder";
        const e = String(ext || "").toLowerCase();
        if (["png", "jpg", "jpeg", "webp", "gif", "svg", "heic", "bmp"].indexOf(e) >= 0) return "pictures";
        if (["mp4", "mkv", "mov", "webm", "avi"].indexOf(e) >= 0) return "videos";
        if (["mp3", "flac", "wav", "ogg", "m4a", "opus"].indexOf(e) >= 0) return "music";
        if (e === "pdf") return "pdf";
        if (["txt", "md", "markdown", "doc", "docx", "odt", "rtf"].indexOf(e) >= 0) return "documents";
        if (["rs", "kt", "kts", "cpp", "c", "h", "hpp", "py", "js", "ts", "tsx", "jsx", "qml", "go", "sh", "json", "toml", "yaml", "yml", "xml", "html", "css", "sql"].indexOf(e) >= 0) return "code";
        if (["zip", "tar", "gz", "7z", "zst", "rar", "xz"].indexOf(e) >= 0) return "archive";
        return "file";
    }

    function entryLocationSubpath(entry) {
        if (!entry || !entry.rel_path) return "";
        const rel = String(entry.rel_path);
        const slash = rel.lastIndexOf("/");
        if (slash <= 0) return "";
        const parentRel = rel.slice(0, slash);
        if (Daemon.currentPath.length > 0 && parentRel === Daemon.currentPath) return "";
        if (Daemon.currentPath.length > 0 && parentRel.indexOf(Daemon.currentPath + "/") === 0) {
            return parentRel.slice(Daemon.currentPath.length + 1).replace(/\//g, " / ");
        }
        return parentRel.replace(/\//g, " / ");
    }

    // Folio-style PathBar search / live type-to-filter helpers
    function openRecursiveSearch() {
        searchDebounce.stop();
        const carried = root.filterMode ? root.localFilter.trim() : Daemon.searchQuery;
        root.filterMode = false;
        root.localFilter = "";
        root.searchActive = true;
        pathSearchField.text = carried;
        if (carried.length > 0) {
            Daemon.setSearchQuery(carried);
        }
        pathSearchField.forceActiveFocus();
        pathSearchField.cursorPosition = pathSearchField.text.length;
    }

    function startTypeFilter(ch) {
        if (!ch || ch.length === 0) return;
        if (!root.searchActive) {
            root.filterMode = true;
            root.searchActive = true;
            root.localFilter = ch;
            pathSearchField.text = ch;
        } else if (root.filterMode) {
            root.localFilter = root.localFilter + ch;
            pathSearchField.text = root.localFilter;
        } else {
            pathSearchField.text = pathSearchField.text + ch;
            searchDebounce.restart();
        }
        pathSearchField.forceActiveFocus();
        pathSearchField.cursorPosition = pathSearchField.text.length;
    }

    function closeSearch(returnFocusToList) {
        searchDebounce.stop();
        root.searchActive = false;
        root.filterMode = false;
        root.localFilter = "";
        pathSearchField.text = "";
        if (Daemon.searchQuery.length > 0) {
            Daemon.setSearchQuery("");
        }
        if (returnFocusToList) {
            vaultKeyScope.forceActiveFocus();
        }
    }

    Timer {
        id: searchDebounce
        interval: 150
        onTriggered: {
            if (!root.filterMode) {
                Daemon.setSearchQuery(pathSearchField.text.trim());
            }
        }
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

    // Folio-style count for folders ("7 items" / "Empty"), crisp byte size for files
    function formatRowMetaSize(entry) {
        if (!entry) return "—";
        if (entry.is_dir) {
            const cnt = Number(entry.item_count || 0);
            if (cnt === 0) return "Empty";
            return cnt + (cnt === 1 ? " item" : " items");
        }
        const sz = Number(entry.size || 0);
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
            root.closeSearch(false);
            Daemon.browsePath(item.rel_path);
        } else {
            Daemon.openDriveItem(item.rel_path);
        }
    }

    function openQuickLook(item) {
        if (!item || item.is_dir) return;
        const list = root.sortedFileEntries || [];
        let files = [];
        let targetIdx = -1;
        for (let i = 0; i < list.length; i++) {
            if (!list[i].is_dir) {
                if (list[i].rel_path === item.rel_path) targetIdx = files.length;
                files.push(list[i]);
            }
        }
        if (targetIdx >= 0) {
            root.quickLookFiles = files;
            root.quickLookIndex = targetIdx;
        }
    }

    function copySelectedPath() {
        const item = root.focusedOrSelectedSingleItem();
        const abs = Daemon.driveItemAbsPath(item ? item.rel_path : Daemon.currentPath);
        if (abs && abs.length > 0) Daemon.copyText(abs);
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

    // Keep selection & search coherent when navigating folders or deleting items
    Connections {
        target: Daemon
        function onFilesChanged() {
            if (Daemon.currentPath !== root.lastSelectionDir) {
                root.lastSelectionDir = Daemon.currentPath;
                root.lastSelectionQuery = Daemon.searchQuery;
                root.clearSelection(true);
                if (root.filterMode || root.localFilter.length > 0) {
                    root.filterMode = false;
                    root.localFilter = "";
                    root.searchActive = Daemon.searchQuery.length > 0;
                    if (!root.searchActive) pathSearchField.text = "";
                }
                return;
            }
            if (Daemon.searchQuery !== root.lastSelectionQuery) {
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

    // Keyboard-first shortcuts (Folio-grade: cleanly disabled while typing or in modals)
    Shortcut {
        sequences: ["/", "Ctrl+F"]
        enabled: root.currentTab === 0 && !root.anyModalOpen && (!root.typingInField || activeFocusItem !== pathSearchField)
        onActivated: root.openRecursiveSearch()
    }
    Shortcut {
        sequences: ["Ctrl+Shift+N", "Ctrl+N"]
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
        sequence: "Ctrl+S"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField
        onActivated: root.cycleSortOrder()
    }
    Shortcut {
        sequence: "Ctrl+Shift+C"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField
        onActivated: root.copySelectedPath()
    }
    Shortcut {
        sequence: "F5"
        enabled: !root.anyModalOpen
        onActivated: {
            Daemon.refreshFiles();
            if (Daemon.trustedPeers.length > 0) Daemon.syncNow();
        }
    }
    Shortcut {
        sequence: "Escape"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField
        onActivated: {
            if (fileContextMenu.opened) {
                fileContextMenu.close();
            } else if (root.showNewFolderBar) {
                root.showNewFolderBar = false;
                vaultKeyScope.forceActiveFocus();
            } else if (root.selectedPaths.length > 0) {
                root.clearSelection(false);
            } else if (root.searchActive || Daemon.searchQuery.length > 0 || root.localFilter.length > 0) {
                root.closeSearch(true);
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
        enabled: root.currentTab === 0 && !root.anyModalOpen && Daemon.canGoBack
        onActivated: Daemon.goBack()
    }
    Shortcut {
        sequence: "Alt+Right"
        enabled: root.currentTab === 0 && !root.anyModalOpen && Daemon.canGoForward
        onActivated: Daemon.goForward()
    }
    Shortcut {
        sequence: "Down"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusBy(1, false); }
    }
    Shortcut {
        sequence: "Up"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusBy(-1, false); }
    }
    Shortcut {
        sequence: "Shift+Down"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusBy(1, true); }
    }
    Shortcut {
        sequence: "Shift+Up"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusBy(-1, true); }
    }
    Shortcut {
        sequence: "Ctrl+Down"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: {
            root.keyboardMode = true;
            const list = root.sortedFileEntries;
            root.focusedIndex = Math.min(list.length - 1, Math.max(0, root.focusedIndex + 1));
            root.ensureIndexVisible(root.focusedIndex);
        }
    }
    Shortcut {
        sequence: "Ctrl+Up"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: {
            root.keyboardMode = true;
            root.focusedIndex = Math.max(0, root.focusedIndex - 1);
            root.ensureIndexVisible(root.focusedIndex);
        }
    }
    Shortcut {
        sequence: "Left"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && Daemon.currentPath.length > 0
        onActivated: { root.keyboardMode = true; Daemon.navigateUp(); }
    }
    Shortcut {
        sequence: "Right"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && root.sortedFileEntries.length > 0
        onActivated: {
            root.keyboardMode = true;
            const item = root.focusedOrSelectedSingleItem();
            if (item && item.is_dir) Daemon.browsePath(item.rel_path);
        }
    }
    Shortcut {
        sequence: "Home"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusTo(0, false); }
    }
    Shortcut {
        sequence: "Shift+Home"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusTo(0, true); }
    }
    Shortcut {
        sequence: "End"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusTo(root.sortedFileEntries.length - 1, false); }
    }
    Shortcut {
        sequence: "Shift+End"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: { root.keyboardMode = true; root.moveFocusTo(root.sortedFileEntries.length - 1, true); }
    }
    // Space = Quick Look preview on file (Ctrl+Space = toggle selection on any item, matching Folio!)
    Shortcut {
        sequence: "Space"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && root.sortedFileEntries.length > 0
        onActivated: {
            const item = root.focusedOrSelectedSingleItem();
            if (item && !item.is_dir) {
                root.openQuickLook(item);
            } else if (item && item.is_dir) {
                const idx = root.focusedIndex >= 0 ? root.focusedIndex : 0;
                root.toggleIndexSelection(idx);
            }
        }
    }
    Shortcut {
        sequence: "Ctrl+Space"
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && root.sortedFileEntries.length > 0
        onActivated: {
            root.keyboardMode = true;
            const idx = root.focusedIndex >= 0 ? root.focusedIndex : 0;
            root.toggleIndexSelection(idx);
        }
    }
    Shortcut {
        sequences: ["Alt+Return", "Alt+Enter", "Menu"]
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField
        onActivated: {
            const item = root.focusedOrSelectedSingleItem();
            fileContextMenu.openNearSelection(item);
        }
    }
    Shortcut {
        sequences: ["Return", "Enter"]
        enabled: root.currentTab === 0 && !root.anyModalOpen && !root.typingInField && !fileContextMenu.opened && root.sortedFileEntries.length > 0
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
        sequence: "?"
        enabled: !root.typingInField && (!root.anyModalOpen || root.showHelpOverlay)
        onActivated: root.showHelpOverlay = !root.showHelpOverlay
    }
    Shortcut {
        sequence: "Ctrl+1"
        enabled: !root.anyModalOpen
        onActivated: { root.currentTab = 0; Daemon.refreshFiles(); vaultKeyScope.forceActiveFocus(); }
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

    component IconToolBtn: Rectangle {
        id: itBtn
        property string glyphName: "search"
        property string tipText: ""
        property bool active: false
        property bool btnEnabled: true
        signal clicked()

        implicitWidth: 28
        implicitHeight: 28
        Layout.preferredWidth: 28
        Layout.preferredHeight: 28
        radius: Math.min(6, Math.max(4, Theme.radius))
        color: itBtn.active
               ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.16)
               : (itBtnMa.containsMouse && itBtn.btnEnabled
                  ? Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.08)
                  : "transparent")
        opacity: itBtn.btnEnabled ? 1.0 : 0.32

        Glyph {
            anchors.centerIn: parent
            name: itBtn.glyphName
            size: 15
            color: itBtn.active || (itBtnMa.containsMouse && itBtn.btnEnabled) ? Theme.accent : Theme.muted
        }

        MouseArea {
            id: itBtnMa
            anchors.fill: parent
            hoverEnabled: true
            enabled: itBtn.btnEnabled
            cursorShape: itBtn.btnEnabled ? Qt.PointingHandCursor : Qt.ArrowCursor
            onClicked: itBtn.clicked()
        }
        ToolTip.visible: itBtn.tipText.length > 0 && itBtnMa.containsMouse
        ToolTip.delay: 300
        ToolTip.text: itBtn.tipText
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

    Item {
        anchors.fill: parent
        enabled: root.settled
        opacity: root.settled ? 1.0 : 0.0
        Behavior on opacity { NumberAnimation { duration: 90 } }

        // Mouse back/forward thumb buttons navigate Vault history like Folio
        MouseArea {
            anchors.fill: parent
            enabled: root.currentTab === 0 && !root.anyModalOpen
            acceptedButtons: Qt.BackButton | Qt.ForwardButton
            onPressed: function(mouse) {
                if (mouse.button === Qt.BackButton) Daemon.goBack();
                else if (mouse.button === Qt.ForwardButton) Daemon.goForward();
            }
        }

    RowLayout {
        anchors.fill: parent
        spacing: 0

        // === ADAPTIVE FOLIO-STYLE SIDEBAR (Vault · Pairing · Trash + Settings & Sync Footer) ===
        Rectangle {
            Layout.preferredWidth: root.compactRail ? 56 : 188
            Layout.minimumWidth: root.compactRail ? 56 : 188
            Layout.fillHeight: true
            color: Theme.surface

            Rectangle {
                anchors.right: parent.right
                width: 1
                height: parent.height
                color: Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.10)
            }

            ColumnLayout {
                anchors.fill: parent
                anchors.leftMargin: root.compactRail ? 8 : 12
                anchors.rightMargin: root.compactRail ? 8 : 12
                anchors.topMargin: 12
                anchors.bottomMargin: 12
                spacing: 2

                // Brand: Vault Monogram Logo + tracked VALISE wordmark
                RowLayout {
                    spacing: 9
                    Layout.alignment: root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft
                    Layout.leftMargin: root.compactRail ? 0 : 8
                    Layout.topMargin: 2
                    Layout.bottomMargin: 14
                    Image {
                        source: "qrc:/qt/qml/Valise/qml/valise-logo.svg"
                        sourceSize.width: 26
                        sourceSize.height: 26
                        width: 26
                        height: 26
                        smooth: true
                    }
                    Text {
                        visible: !root.compactRail
                        text: "V A L I S E"
                        color: Theme.accent
                        font.pixelSize: 12
                        font.weight: Font.DemiBold
                    }
                }

                Text {
                    visible: !root.compactRail
                    text: "WORKSPACE"
                    color: Theme.muted
                    font.pixelSize: 10
                    font.weight: Font.DemiBold
                    font.letterSpacing: 1.3
                    Layout.leftMargin: 10
                    Layout.bottomMargin: 4
                    opacity: 0.72
                }

                // Pure Workspace Navigation: Vault · Pairing · Trash
                Repeater {
                    model: [
                        { label: "Vault", glyph: "vault" },
                        { label: "Pairing", glyph: "pairing" },
                        { label: "Trash", glyph: "trash" }
                    ]
                    delegate: Rectangle {
                        required property int index
                        required property var modelData
                        Layout.fillWidth: true
                        height: 34
                        radius: Math.min(7, Math.max(4, Theme.radius))
                        color: root.currentTab === index
                               ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                               : (navHover.containsMouse ? Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.055) : "transparent")

                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.compactRail ? 0 : 10
                            anchors.rightMargin: root.compactRail ? 0 : 10
                            spacing: 9
                            Item {
                                Layout.alignment: Qt.AlignVCenter | (root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft)
                                Layout.fillWidth: root.compactRail
                                Layout.preferredWidth: 16
                                Layout.preferredHeight: 16
                                Glyph {
                                    anchors.centerIn: parent
                                    name: modelData.glyph
                                    size: 15
                                    color: root.currentTab === index ? Theme.accent : Theme.muted
                                }
                            }
                            Text {
                                visible: !root.compactRail
                                text: modelData.label
                                color: root.currentTab === index ? Theme.foreground : Theme.muted
                                font.pixelSize: 13
                                font.weight: root.currentTab === index ? Font.DemiBold : Font.Normal
                                Layout.fillWidth: true
                            }
                            // Pairing request badge dot
                            Rectangle {
                                visible: !root.compactRail && index === 1 && Daemon.pendingPairs.length > 0
                                Layout.preferredWidth: 7
                                Layout.preferredHeight: 7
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
                            anchors.margins: 6
                            width: 6
                            height: 6
                            radius: 3
                            color: index === 1 ? Theme.accent : Theme.muted
                        }

                        MouseArea {
                            id: navHover
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: {
                                root.currentTab = index;
                                if (index === 0) {
                                    Daemon.refreshFiles();
                                    vaultKeyScope.forceActiveFocus();
                                }
                            }
                        }
                        ToolTip.visible: root.compactRail && navHover.containsMouse
                        ToolTip.text: modelData.label
                    }
                }

                Item { Layout.fillHeight: true }

                // Settings button anchored cleanly above ambient status footer (pure monochrome vector gear)
                Rectangle {
                    Layout.fillWidth: true
                    height: 34
                    radius: Math.min(7, Math.max(4, Theme.radius))
                    color: root.showSettingsModal
                           ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                           : (settingsNavHover.containsMouse ? Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.055) : "transparent")
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: root.compactRail ? 0 : 10
                        anchors.rightMargin: root.compactRail ? 0 : 10
                        spacing: 9
                        Item {
                            Layout.alignment: Qt.AlignVCenter | (root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft)
                            Layout.fillWidth: root.compactRail
                            Layout.preferredWidth: 16
                            Layout.preferredHeight: 16
                            Glyph {
                                anchors.centerIn: parent
                                name: "settings"
                                size: 15
                                color: (root.showSettingsModal || settingsNavHover.containsMouse) ? Theme.accent : Theme.muted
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
                    color: Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.10)
                }

                // Ambient Sync Status & Vault Footer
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
                    Layout.bottomMargin: 2
                    spacing: 5

                    RowLayout {
                        Layout.alignment: root.compactRail ? Qt.AlignHCenter : Qt.AlignLeft
                        spacing: 7
                        Rectangle {
                            id: footerDot
                            Layout.preferredWidth: 7
                            Layout.preferredHeight: 7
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
                        opacity: 0.80
                        elide: Text.ElideRight
                        Layout.fillWidth: true
                    }

                    // Quiet shortcut to open ~/Valise in system file manager
                    Rectangle {
                        visible: !root.compactRail
                        Layout.fillWidth: true
                        Layout.topMargin: 2
                        height: 26
                        radius: Math.min(6, Math.max(4, Theme.radius))
                        color: openVaultHover.containsMouse ? Theme.surfaceAlt : Theme.background
                        border.width: 1
                        border.color: Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.10)
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: 8
                            anchors.rightMargin: 8
                            spacing: 6
                            Text {
                                text: "~/Valise"
                                color: Theme.muted
                                font.family: "monospace"
                                font.pixelSize: 11
                                elide: Text.ElideMiddle
                                Layout.fillWidth: true
                            }
                            Glyph {
                                name: "open"
                                size: 12
                                color: openVaultHover.containsMouse ? Theme.accent : Theme.muted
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
            readonly property bool compactTopBar: width < 660
            readonly property bool hideModifiedCol: width < 540
            Layout.fillWidth: true
            Layout.minimumWidth: 0
            Layout.fillHeight: true
            clip: true
            currentIndex: root.currentTab

            // =================================================================
            // TAB 0: VAULT (FOLIO-GRADE PATH BAR + COMPACT LIST + QUICK LOOK)
            // =================================================================
            FocusScope {
                id: vaultKeyScope
                focus: root.currentTab === 0 && !root.anyModalOpen

                // Folio-style instant type-to-filter: typing any letter/digit narrows the current folder live
                Keys.onPressed: function(ev) {
                    if (root.anyModalOpen || root.typingInField || fileContextMenu.opened) return;
                    if (ev.modifiers & (Qt.ControlModifier | Qt.AltModifier | Qt.MetaModifier)) return;
                    const t = ev.text;
                    if (!t || t.length !== 1) return;
                    if (t === " " || t === "/" || t === "?") return;
                    const code = t.charCodeAt(0);
                    if (code >= 33 && code !== 127) {
                        root.startTypeFilter(t);
                        ev.accepted = true;
                    }
                }

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 0

                    // === UNIFIED 52px FOLIO TOP PATH BAR (pwd breadcrumbs <-> live in-place search/filter) ===
                    Rectangle {
                        Layout.fillWidth: true
                        height: 52
                        color: Theme.background
                        Rectangle {
                            anchors.bottom: parent.bottom
                            width: parent.width
                            height: 1
                            color: Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.10)
                        }

                        // Whisper-thin 2px animated gold sync bar along top bar bottom while active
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

                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin
                            anchors.rightMargin: root.pageMargin - 4
                            spacing: 6

                            // Live 3-State Sync Dot (always calmly accessible)
                            Item {
                                id: headerStatusDot
                                Layout.preferredWidth: 16
                                Layout.preferredHeight: 16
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
                                              : Qt.rgba(Theme.muted.r, Theme.muted.g, Theme.muted.b, 0.45))
                                    Behavior on color { ColorAnimation { duration: 240 } }

                                    SequentialAnimation on opacity {
                                        running: headerStatusDot.isSyncing
                                        loops: Animation.Infinite
                                        NumberAnimation { from: 1.0; to: 0.30; duration: 650; easing.type: Easing.InOutSine }
                                        NumberAnimation { from: 0.30; to: 1.0; duration: 650; easing.type: Easing.InOutSine }
                                        onRunningChanged: if (!running) dotCircle.opacity = 1.0
                                    }
                                }
                                MouseArea {
                                    id: dotArea
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: {
                                        if (Daemon.trustedPeers.length === 0) root.currentTab = 1;
                                        else if (!headerStatusDot.isSyncing) Daemon.syncNow();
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

                            // Back / Forward history arrows (Folio style)
                            IconToolBtn {
                                visible: !root.searchActive && (Daemon.canGoBack || Daemon.canGoForward)
                                glyphName: "back"
                                tipText: "Back (Alt+←)"
                                btnEnabled: Daemon.canGoBack
                                onClicked: Daemon.goBack()
                            }
                            IconToolBtn {
                                visible: !root.searchActive && (Daemon.canGoBack || Daemon.canGoForward)
                                glyphName: "forward"
                                tipText: "Forward (Alt+→)"
                                btnEnabled: Daemon.canGoForward
                                onClicked: Daemon.goForward()
                            }

                            // MODE A: Folio-style scrollable pwd path breadcrumbs (keeps current folder at tail!)
                            Flickable {
                                id: crumbFlick
                                visible: !root.searchActive
                                Layout.fillWidth: true
                                Layout.fillHeight: true
                                Layout.minimumWidth: 80
                                contentWidth: Math.max(width, crumbRow.implicitWidth + 8)
                                clip: true
                                boundsBehavior: Flickable.StopAtBounds
                                function revealEnd() { contentX = Math.max(0, contentWidth - width); }
                                onContentWidthChanged: revealEnd()
                                onWidthChanged: revealEnd()

                                Row {
                                    id: crumbRow
                                    x: 2
                                    anchors.verticalCenter: parent.verticalCenter
                                    spacing: 8

                                    Text {
                                        text: "Vault"
                                        color: Daemon.currentPath.length === 0
                                               ? Theme.foreground
                                               : (vaultCrumbMa.containsMouse ? Theme.foreground : Theme.muted)
                                        font.pixelSize: 14
                                        font.weight: Daemon.currentPath.length === 0 ? Font.DemiBold : Font.Normal
                                        MouseArea {
                                            id: vaultCrumbMa
                                            anchors.fill: parent
                                            anchors.margins: -4
                                            hoverEnabled: true
                                            cursorShape: Qt.PointingHandCursor
                                            onClicked: Daemon.browsePath("")
                                        }
                                    }

                                    Repeater {
                                        model: Daemon.currentPath.length > 0 ? Daemon.currentPath.split("/") : []
                                        delegate: Row {
                                            required property int index
                                            required property string modelData
                                            readonly property bool isLast: index === (Daemon.currentPath.split("/").length - 1)
                                            spacing: 8
                                            Text {
                                                text: "/"
                                                color: Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.30)
                                                font.pixelSize: 14
                                            }
                                            Text {
                                                text: modelData
                                                color: isLast
                                                       ? Theme.foreground
                                                       : (segCrumbMa.containsMouse ? Theme.foreground : Theme.muted)
                                                font.pixelSize: 14
                                                font.weight: isLast ? Font.DemiBold : Font.Normal
                                                MouseArea {
                                                    id: segCrumbMa
                                                    anchors.fill: parent
                                                    anchors.margins: -4
                                                    hoverEnabled: true
                                                    cursorShape: isLast ? Qt.ArrowCursor : Qt.PointingHandCursor
                                                    onClicked: {
                                                        if (!isLast) {
                                                            const parts = Daemon.currentPath.split("/");
                                                            Daemon.browsePath(parts.slice(0, index + 1).join("/"));
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // MODE B: Folio-style in-place PathBar Search / Live Filter Field
                            Rectangle {
                                visible: root.searchActive
                                Layout.fillWidth: true
                                Layout.minimumWidth: 120
                                height: 32
                                radius: Math.min(7, Math.max(4, Theme.radius))
                                color: Theme.surface
                                border.width: 1
                                border.color: pathSearchField.activeFocus ? Theme.accent : Theme.border

                                RowLayout {
                                    anchors.fill: parent
                                    anchors.leftMargin: 10
                                    anchors.rightMargin: 8
                                    spacing: 8

                                    Glyph {
                                        name: "search"
                                        size: 14
                                        color: Theme.accent
                                    }

                                    TextInput {
                                        id: pathSearchField
                                        Layout.fillWidth: true
                                        Layout.minimumWidth: 60
                                        color: Theme.foreground
                                        selectionColor: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.35)
                                        selectedTextColor: Theme.foreground
                                        font.pixelSize: 13
                                        clip: true
                                        verticalAlignment: TextInput.AlignVCenter
                                        onTextEdited: {
                                            if (root.filterMode) {
                                                root.localFilter = text;
                                            } else {
                                                searchDebounce.restart();
                                            }
                                        }
                                        // Folio magic: pressing "/" while filtering escalates to recursive search!
                                        Keys.onPressed: function(ev) {
                                            if (root.filterMode && ev.text === "/") {
                                                root.openRecursiveSearch();
                                                ev.accepted = true;
                                            }
                                        }
                                        Keys.onEscapePressed: root.closeSearch(true)
                                        Keys.onDownPressed: {
                                            searchDebounce.stop();
                                            if (!root.filterMode && text.trim() !== Daemon.searchQuery) {
                                                Daemon.setSearchQuery(text.trim());
                                            }
                                            if (root.sortedFileEntries.length > 0) {
                                                vaultKeyScope.forceActiveFocus();
                                                root.keyboardMode = true;
                                                root.moveFocusTo(0, false);
                                            }
                                        }
                                        onAccepted: {
                                            searchDebounce.stop();
                                            if (root.filterMode) {
                                                // Folio openFirst(): Enter while narrowing opens top match directly!
                                                if (text.trim().length === 0) {
                                                    root.closeSearch(true);
                                                } else if (root.sortedFileEntries.length > 0) {
                                                    const first = root.sortedFileEntries[0];
                                                    root.closeSearch(true);
                                                    root.openItemDefault(first);
                                                }
                                            } else {
                                                Daemon.setSearchQuery(text.trim());
                                                if (text.trim().length === 0) {
                                                    root.closeSearch(true);
                                                } else {
                                                    vaultKeyScope.forceActiveFocus();
                                                    if (root.sortedFileEntries.length > 0) {
                                                        root.keyboardMode = true;
                                                        root.moveFocusTo(0, false);
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    // Quiet right-aligned scope label that stays visible while typing (Folio PathBar signature!)
                                    Text {
                                        visible: parent.width > 240
                                        text: root.filterMode
                                              ? ("Filter " + root.currentFolderDisplayName)
                                              : ("Search " + root.currentFolderDisplayName + " and below")
                                        color: Theme.muted
                                        font.pixelSize: 11
                                        opacity: 0.78
                                        elide: Text.ElideRight
                                        Layout.maximumWidth: 210
                                    }

                                    Rectangle {
                                        Layout.preferredWidth: 20
                                        Layout.preferredHeight: 20
                                        radius: 4
                                        color: clearSearchMa.containsMouse ? Theme.surfaceAlt : "transparent"
                                        Glyph { anchors.centerIn: parent; name: "close"; size: 12; color: Theme.muted }
                                        MouseArea {
                                            id: clearSearchMa
                                            anchors.fill: parent
                                            hoverEnabled: true
                                            cursorShape: Qt.PointingHandCursor
                                            onClicked: root.closeSearch(true)
                                        }
                                    }
                                }
                            }

                            // Compact right-hand tools (quiet icon buttons + primary actions)
                            IconToolBtn {
                                visible: !root.searchActive
                                glyphName: "search"
                                tipText: "Search Vault and below (/)"
                                onClicked: root.openRecursiveSearch()
                            }

                            IconToolBtn {
                                id: sortToolBtn
                                glyphName: "sort"
                                tipText: "Sort order (Ctrl+S)"
                                active: sortPopup.opened
                                onClicked: sortPopup.openBelow(sortToolBtn)
                            }

                            IconToolBtn {
                                glyphName: "folder-plus"
                                tipText: "New folder (Ctrl+Shift+N)"
                                active: root.showNewFolderBar
                                onClicked: {
                                    root.showNewFolderBar = !root.showNewFolderBar;
                                    if (root.showNewFolderBar) {
                                        inlineFolderName.text = "";
                                        inlineFolderName.forceActiveFocus();
                                    } else {
                                        vaultKeyScope.forceActiveFocus();
                                    }
                                }
                            }

                            ActionBtn {
                                visible: !mainStack.compactTopBar
                                implicitHeight: 28
                                leftPadding: 10
                                rightPadding: 10
                                font.pixelSize: 12
                                text: "+ Folder"
                                onClicked: root.openFolderPicker()
                            }

                            ActionBtn {
                                implicitHeight: 28
                                leftPadding: 10
                                rightPadding: 10
                                font.pixelSize: 12
                                text: mainStack.compactTopBar ? "+" : "+ Files"
                                primary: true
                                onClicked: Daemon.pickAndImportFiles()
                            }
                        }
                    }

                    // Slim Live Activity Banner (Copying / Indexing / Syncing — only visible when active!)
                    Rectangle {
                        visible: !!Daemon.progress.active
                        Layout.fillWidth: true
                        height: 32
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
                                Layout.preferredWidth: 6
                                Layout.preferredHeight: 6
                                radius: 3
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
                                font.pixelSize: 11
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
                                implicitHeight: 22
                                font.pixelSize: 11
                                onClicked: Daemon.cancelTransfer()
                            }
                        }
                    }

                    // Inline Conflicts Banner (visible ONLY when a sync conflict needs your decision)
                    Rectangle {
                        visible: Daemon.conflicts.length > 0
                        Layout.fillWidth: true
                        Layout.preferredHeight: conflictBannerCol.implicitHeight + 18
                        implicitHeight: conflictBannerCol.implicitHeight + 18
                        color: Qt.rgba(root.amberColor.r, root.amberColor.g, root.amberColor.b, 0.10)
                        Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Qt.rgba(root.amberColor.r, root.amberColor.g, root.amberColor.b, 0.35) }
                        ColumnLayout {
                            id: conflictBannerCol
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin
                            anchors.rightMargin: root.pageMargin
                            anchors.topMargin: 9
                            anchors.bottomMargin: 9
                            spacing: 8
                            Text {
                                text: "Sync conflict (" + Daemon.conflicts.length + ") — choose which version to keep"
                                color: root.amberColor
                                font.pixelSize: 12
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
                                    ActionBtn { text: "Keep Main"; implicitHeight: 26; font.pixelSize: 12; onClicked: Daemon.resolveConflict(modelData.folder_id, modelData.conflict_rel_path, "keep_canonical") }
                                    ActionBtn { text: "Keep Copy"; implicitHeight: 26; font.pixelSize: 12; positive: true; onClicked: Daemon.resolveConflict(modelData.folder_id, modelData.conflict_rel_path, "keep_conflict") }
                                }
                            }
                        }
                    }

                    // Crisp inline New Folder bar
                    Rectangle {
                        visible: root.showNewFolderBar
                        Layout.fillWidth: true
                        height: 46
                        color: Theme.surface
                        Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.border }
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin
                            anchors.rightMargin: root.pageMargin
                            spacing: 10
                            Glyph { name: "folder-plus"; size: 16; color: Theme.accent }
                            TextField {
                                id: inlineFolderName
                                Layout.fillWidth: true
                                implicitHeight: 30
                                placeholderText: "New folder name..."
                                color: Theme.foreground
                                placeholderTextColor: Theme.muted
                                font.pixelSize: 13
                                leftPadding: 10
                                rightPadding: 10
                                background: Rectangle {
                                    radius: Math.min(7, Math.max(4, Theme.radius))
                                    color: Theme.background
                                    border.width: 1
                                    border.color: parent.activeFocus ? Theme.accent : Theme.border
                                }
                                Keys.onEscapePressed: { root.showNewFolderBar = false; vaultKeyScope.forceActiveFocus(); }
                                onAccepted: {
                                    if (text.trim().length > 0) {
                                        Daemon.createFolder(text.trim());
                                        text = "";
                                        root.showNewFolderBar = false;
                                        vaultKeyScope.forceActiveFocus();
                                    }
                                }
                            }
                            ActionBtn {
                                text: "Create"
                                primary: true
                                implicitHeight: 28
                                font.pixelSize: 12
                                onClicked: {
                                    if (inlineFolderName.text.trim().length > 0) {
                                        Daemon.createFolder(inlineFolderName.text.trim());
                                        inlineFolderName.text = "";
                                        root.showNewFolderBar = false;
                                        vaultKeyScope.forceActiveFocus();
                                    }
                                }
                            }
                            ActionBtn {
                                subtle: true
                                text: "Cancel"
                                implicitHeight: 28
                                font.pixelSize: 12
                                onClicked: { root.showNewFolderBar = false; vaultKeyScope.forceActiveFocus(); }
                            }
                        }
                    }

                    // Contextual Batch Selection Bar (appears ONLY for 2+ selected items — zero layout jump on single clicks!)
                    Rectangle {
                        visible: root.selectedPaths.length >= 2 && root.sortedFileEntries.length > 0
                        Layout.fillWidth: true
                        height: 36
                        color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.10)
                        Rectangle {
                            anchors.bottom: parent.bottom
                            width: parent.width
                            height: 1
                            color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.25)
                        }
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin
                            anchors.rightMargin: root.pageMargin - 4
                            spacing: 10

                            Text {
                                text: {
                                    const n = root.selectedPaths.length;
                                    return root.selectedTotalBytes > 0
                                           ? (n + " selected · " + Daemon.formatBytes(root.selectedTotalBytes))
                                           : (n + " selected");
                                }
                                color: Theme.foreground
                                font.pixelSize: 12
                                font.weight: Font.DemiBold
                            }

                            ActionBtn {
                                subtle: true
                                implicitHeight: 24
                                font.pixelSize: 12
                                text: root.allSelected ? "Deselect all" : "Select all"
                                onClicked: root.allSelected ? root.clearSelection(false) : root.selectAllEntries()
                            }

                            Item { Layout.fillWidth: true }

                            ActionBtn {
                                implicitHeight: 24
                                font.pixelSize: 12
                                text: "Move"
                                onClicked: root.startMoveSelected()
                            }

                            ActionBtn {
                                danger: true
                                implicitHeight: 24
                                font.pixelSize: 12
                                text: "Delete"
                                onClicked: root.startDeleteSelected()
                            }

                            IconToolBtn {
                                glyphName: "close"
                                tipText: "Clear selection (Esc)"
                                onClicked: root.clearSelection(false)
                            }
                        }
                    }

                    // Quiet Sortable Column Header Strip (Folio alignment: Name left, Size right, Modified left)
                    Rectangle {
                        visible: root.sortedFileEntries.length > 0
                        Layout.fillWidth: true
                        height: 28
                        color: Theme.background
                        Rectangle {
                            anchors.bottom: parent.bottom
                            width: parent.width
                            height: 1
                            color: Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.08)
                        }
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin + 2
                            anchors.rightMargin: root.pageMargin + 2
                            spacing: 12

                            // Spacer matching 20px row icon slot
                            Item { Layout.preferredWidth: 20; height: 1 }

                            Item {
                                Layout.fillWidth: true
                                height: parent.height
                                Text {
                                    anchors.verticalCenter: parent.verticalCenter
                                    text: "NAME" + (root.sortField === "name" ? (root.sortAsc ? " ↑" : " ↓") : "")
                                    color: root.sortField === "name" ? Theme.accent : Theme.muted
                                    font.pixelSize: 10
                                    font.weight: Font.DemiBold
                                    font.letterSpacing: 0.9
                                }
                                MouseArea {
                                    anchors.fill: parent
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.toggleSort("name")
                                }
                            }

                            Item {
                                Layout.preferredWidth: 92
                                height: parent.height
                                Text {
                                    anchors.verticalCenter: parent.verticalCenter
                                    anchors.right: parent.right
                                    text: "SIZE" + (root.sortField === "size" ? (root.sortAsc ? " ↑" : " ↓") : "")
                                    color: root.sortField === "size" ? Theme.accent : Theme.muted
                                    font.pixelSize: 10
                                    font.weight: Font.DemiBold
                                    font.letterSpacing: 0.9
                                }
                                MouseArea {
                                    anchors.fill: parent
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.toggleSort("size")
                                }
                            }

                            Item {
                                visible: !mainStack.hideModifiedCol
                                Layout.preferredWidth: 106
                                Layout.leftMargin: 8
                                height: parent.height
                                Text {
                                    anchors.verticalCenter: parent.verticalCenter
                                    text: "MODIFIED" + (root.sortField === "modified" ? (root.sortAsc ? " ↑" : " ↓") : "")
                                    color: root.sortField === "modified" ? Theme.accent : Theme.muted
                                    font.pixelSize: 10
                                    font.weight: Font.DemiBold
                                    font.letterSpacing: 0.9
                                }
                                MouseArea {
                                    anchors.fill: parent
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.toggleSort("modified")
                                }
                            }
                        }
                    }

                    // Main Vault File Area (Empty State + Compact 34px ListView + Marquee + Drop)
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

                        // Right-click on empty area opens Vault actions menu
                        MouseArea {
                            visible: root.sortedFileEntries.length === 0
                            anchors.fill: parent
                            acceptedButtons: Qt.RightButton
                            onClicked: function(mouse) {
                                const pt = mapToItem(root.contentItem, mouse.x, mouse.y);
                                fileContextMenu.openAtPoint(null, pt.x, pt.y);
                            }
                        }

                        // Calm Empty State
                        ColumnLayout {
                            visible: root.sortedFileEntries.length === 0
                            anchors.centerIn: parent
                            width: Math.min(380, parent.width - 48)
                            spacing: 10
                            Image {
                                visible: !root.searchActive && Daemon.searchQuery.length === 0 && root.localFilter.length === 0
                                source: "qrc:/qt/qml/Valise/qml/valise-logo.svg"
                                sourceSize: Qt.size(40, 40)
                                width: 40
                                height: 40
                                opacity: 0.72
                                Layout.alignment: Qt.AlignHCenter
                            }
                            Glyph {
                                visible: root.searchActive || Daemon.searchQuery.length > 0 || root.localFilter.length > 0
                                name: "search"
                                size: 32
                                color: Theme.muted
                                opacity: 0.45
                                Layout.alignment: Qt.AlignHCenter
                                Layout.preferredWidth: 32
                                Layout.preferredHeight: 32
                            }
                            Text {
                                text: (Daemon.searchQuery.length > 0 || root.localFilter.length > 0)
                                      ? ("Nothing matches \"" + (root.filterMode ? root.localFilter : Daemon.searchQuery) + "\"")
                                      : (Daemon.currentPath.length > 0 ? "This folder is empty" : "Your vault is empty")
                                color: Theme.foreground
                                font.pixelSize: 15
                                font.weight: Font.Medium
                                Layout.alignment: Qt.AlignHCenter
                            }
                            Text {
                                text: (Daemon.searchQuery.length > 0 || root.localFilter.length > 0)
                                      ? (root.filterMode ? "Press / to search subfolders too, or Esc to clear." : "Try a different search term or press Esc to clear.")
                                      : "Drag & drop files here, drop into ~/Valise, or include folders and files."
                                color: Theme.muted
                                font.pixelSize: 12
                                wrapMode: Text.Wrap
                                horizontalAlignment: Text.AlignHCenter
                                Layout.fillWidth: true
                            }
                            RowLayout {
                                visible: Daemon.searchQuery.length === 0 && root.localFilter.length === 0
                                Layout.alignment: Qt.AlignHCenter
                                Layout.topMargin: 4
                                spacing: 8
                                ActionBtn { text: "+ Include Folder"; implicitHeight: 30; onClicked: root.openFolderPicker() }
                                ActionBtn { text: "+ Include Files"; implicitHeight: 30; primary: true; onClicked: Daemon.pickAndImportFiles() }
                            }
                        }

                        // === COMPACT 34px FOLIO-STYLE LIST VIEW ===
                        ListView {
                            id: fileList
                            visible: root.sortedFileEntries.length > 0
                            anchors.fill: parent
                            topMargin: 4
                            bottomMargin: 8
                            clip: true
                            model: root.sortedFileEntries
                            ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

                            HoverHandler {
                                onPointChanged: root.keyboardMode = false
                            }

                            // Rubber-band marquee drag selection on empty space + empty-space click/right-click
                            MouseArea {
                                id: marqueeBand
                                z: -1
                                width: fileList.width
                                height: Math.max(fileList.height, fileList.contentHeight + 16)
                                acceptedButtons: Qt.LeftButton | Qt.RightButton
                                property point dragStart: Qt.point(0, 0)
                                property point dragEnd: Qt.point(0, 0)
                                property bool bandActive: false
                                property bool bandDragging: false
                                property bool bandAdding: false
                                property var bandBefore: []

                                onPressed: function(mouse) {
                                    vaultKeyScope.forceActiveFocus();
                                    root.keyboardMode = false;
                                    if (mouse.button === Qt.RightButton) {
                                        const pt = mapToItem(root.contentItem, mouse.x, mouse.y);
                                        fileContextMenu.openAtPoint(null, pt.x, pt.y);
                                        return;
                                    }
                                    const rowIdx = fileList.indexAt(mouse.x, mouse.y);
                                    if (rowIdx >= 0) {
                                        mouse.accepted = false;
                                        return;
                                    }
                                    bandActive = true;
                                    bandDragging = false;
                                    dragStart = Qt.point(mouse.x, mouse.y);
                                    dragEnd = dragStart;
                                    bandAdding = (mouse.modifiers & (Qt.ControlModifier | Qt.AltModifier)) !== 0;
                                    bandBefore = bandAdding ? root.selectedPaths.slice() : [];
                                }
                                onPositionChanged: function(mouse) {
                                    if (!bandActive) return;
                                    dragEnd = Qt.point(mouse.x, mouse.y);
                                    if (!bandDragging && Math.abs(dragEnd.x - dragStart.x) + Math.abs(dragEnd.y - dragStart.y) < 6) {
                                        return;
                                    }
                                    bandDragging = true;
                                    const topY = Math.min(dragStart.y, dragEnd.y);
                                    const botY = Math.max(dragStart.y, dragEnd.y);
                                    const list = root.sortedFileEntries || [];
                                    let next = bandBefore.slice();
                                    for (let i = 0; i < list.length; i++) {
                                        const rowTop = 4 + i * 34;
                                        const rowBot = rowTop + 34;
                                        if (rowBot > topY && rowTop < botY) {
                                            if (next.indexOf(list[i].rel_path) < 0) next.push(list[i].rel_path);
                                        }
                                    }
                                    root.selectedPaths = next;
                                }
                                onReleased: function(mouse) {
                                    if (!bandActive) return;
                                    const wasDrag = bandDragging;
                                    bandActive = false;
                                    bandDragging = false;
                                    if (!wasDrag && !bandAdding) {
                                        root.clearSelection(true);
                                    }
                                }
                                onCanceled: {
                                    bandActive = false;
                                    bandDragging = false;
                                }

                                Rectangle {
                                    visible: marqueeBand.bandDragging
                                    x: Math.min(marqueeBand.dragStart.x, marqueeBand.dragEnd.x)
                                    y: Math.min(marqueeBand.dragStart.y, marqueeBand.dragEnd.y)
                                    width: Math.abs(marqueeBand.dragEnd.x - marqueeBand.dragStart.x)
                                    height: Math.abs(marqueeBand.dragEnd.y - marqueeBand.dragStart.y)
                                    radius: 3
                                    color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                                    border.width: 1
                                    border.color: Theme.accent
                                }
                            }

                            delegate: Item {
                                id: fileRow
                                required property int index
                                required property var modelData
                                readonly property bool isSelected: root.selectedPaths.indexOf(modelData.rel_path) >= 0
                                readonly property bool isFocused: root.focusedIndex === index
                                readonly property bool pointerHovered: rowHover.hovered && !root.keyboardMode
                                readonly property bool showCursorRing: isFocused && !isSelected && root.keyboardMode
                                readonly property bool itemPending: Daemon.pendingPaths.indexOf(modelData.rel_path) >= 0
                                readonly property bool syncInFlight: !!Daemon.progress.active || (Daemon.syncHealth.state || "") === "syncing"
                                readonly property bool isImage: !modelData.is_dir && root.isImageExt(modelData.ext)
                                readonly property string locSubpath: (!root.filterMode && Daemon.searchQuery.length > 0) ? root.entryLocationSubpath(modelData) : ""

                                width: fileList.width
                                height: 34

                                HoverHandler { id: rowHover }

                                // Single clean full-row highlight ("show each state once")
                                Rectangle {
                                    anchors.fill: parent
                                    anchors.leftMargin: Math.max(6, root.pageMargin - 10)
                                    anchors.rightMargin: Math.max(6, root.pageMargin - 10)
                                    radius: Math.min(6, Math.max(4, Theme.radius))
                                    border.width: fileRow.showCursorRing ? 1 : 0
                                    border.color: Theme.accent
                                    color: fileRow.isSelected
                                           ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.17)
                                           : (fileRow.pointerHovered
                                              ? Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.055)
                                              : (fileRow.itemPending
                                                 ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.05)
                                                 : "transparent"))
                                }

                                MouseArea {
                                    anchors.fill: parent
                                    acceptedButtons: Qt.LeftButton | Qt.RightButton
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: function(mouse) {
                                        vaultKeyScope.forceActiveFocus();
                                        root.keyboardMode = false;
                                        if (mouse.button === Qt.RightButton) {
                                            if (!fileRow.isSelected) {
                                                root.selectSingleIndex(fileRow.index);
                                            }
                                            const pt = mapToItem(root.contentItem, mouse.x, mouse.y);
                                            fileContextMenu.openAtPoint(fileRow.modelData, pt.x, pt.y);
                                            return;
                                        }
                                        root.handleItemClick(fileRow.index, fileRow.modelData, mouse.modifiers);
                                    }
                                    onDoubleClicked: function(mouse) {
                                        if (mouse.button === Qt.LeftButton) {
                                            root.openItemDefault(fileRow.modelData);
                                        }
                                    }
                                }

                                RowLayout {
                                    anchors.fill: parent
                                    anchors.leftMargin: root.pageMargin + 2
                                    anchors.rightMargin: root.pageMargin + 2
                                    spacing: 12

                                    // 20x20 local image thumbnail OR crisp monochrome 16px vector Glyph
                                    Item {
                                        Layout.preferredWidth: 20
                                        Layout.preferredHeight: 20
                                        Rectangle {
                                            visible: fileRow.isImage
                                            anchors.fill: parent
                                            radius: Math.min(4, Math.max(2, Theme.radius))
                                            clip: true
                                            color: Theme.surfaceAlt
                                            Image {
                                                anchors.fill: parent
                                                source: fileRow.isImage ? Daemon.driveItemUrl(modelData.rel_path) : ""
                                                sourceSize: Qt.size(48, 48)
                                                fillMode: Image.PreserveAspectCrop
                                                asynchronous: true
                                                smooth: true
                                            }
                                        }
                                        Glyph {
                                            visible: !fileRow.isImage
                                            anchors.centerIn: parent
                                            name: root.glyphForEntry(modelData.is_dir, modelData.ext)
                                            size: 16
                                            color: modelData.is_dir ? Theme.accent : Theme.muted
                                        }
                                    }

                                    // Full-width filename + optional search subfolder + subtle pending sync dot
                                    RowLayout {
                                        Layout.fillWidth: true
                                        Layout.minimumWidth: 80
                                        spacing: 8

                                        Text {
                                            id: rowNameText
                                            text: modelData.name
                                            color: fileRow.isSelected ? Theme.accent : Theme.foreground
                                            font.pixelSize: 13
                                            font.weight: modelData.is_dir ? Font.Medium : Font.Normal
                                            elide: Text.ElideMiddle
                                            Layout.fillWidth: fileRow.locSubpath.length === 0
                                            Layout.maximumWidth: fileRow.locSubpath.length > 0 ? Math.max(140, parent.width * 0.62) : 10000
                                            Layout.minimumWidth: 0
                                        }

                                        Text {
                                            visible: fileRow.locSubpath.length > 0
                                            text: fileRow.locSubpath
                                            color: Theme.muted
                                            font.pixelSize: 11
                                            opacity: 0.72
                                            elide: Text.ElideMiddle
                                            Layout.fillWidth: true
                                            Layout.minimumWidth: 40
                                        }

                                        Rectangle {
                                            id: rowPendingDot
                                            visible: fileRow.itemPending
                                            Layout.preferredWidth: 6
                                            Layout.preferredHeight: 6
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

                                    // Right-aligned Count (for folders) / Byte Size (for files) — recursive size on hover!
                                    Item {
                                        Layout.preferredWidth: 92
                                        Layout.fillHeight: true
                                        Text {
                                            anchors.verticalCenter: parent.verticalCenter
                                            anchors.right: parent.right
                                            width: parent.width
                                            horizontalAlignment: Text.AlignRight
                                            text: root.formatRowMetaSize(modelData)
                                            color: Theme.muted
                                            font.pixelSize: 12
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

                                    // Modified Date
                                    Text {
                                        visible: !mainStack.hideModifiedCol
                                        Layout.preferredWidth: 106
                                        Layout.leftMargin: 8
                                        text: Daemon.formatDate(modelData.mtime_ms)
                                        color: Theme.muted
                                        font.pixelSize: 12
                                        elide: Text.ElideRight
                                    }
                                }

                                ToolTip.visible: rowNameText.truncated && fileRow.pointerHovered && !sizeHoverArea.containsMouse
                                ToolTip.delay: 420
                                ToolTip.text: modelData.name
                            }
                        }

                        // Folio-style floating sort confirmation pill (when cycling sort via Ctrl+S)
                        Rectangle {
                            id: sortSaidBanner
                            property string message: ""
                            function say(msg) {
                                message = msg;
                                sortFadeAnim.stop();
                                opacity = 1.0;
                                sortHideTimer.restart();
                            }
                            anchors.horizontalCenter: parent.horizontalCenter
                            anchors.bottom: parent.bottom
                            anchors.bottomMargin: 14
                            z: 10
                            radius: Math.min(16, Math.max(6, Theme.radius))
                            color: Theme.surfaceAlt
                            border.width: 1
                            border.color: Theme.border
                            implicitWidth: sortSaidLbl.implicitWidth + 24
                            implicitHeight: 30
                            opacity: 0.0
                            visible: opacity > 0.0
                            Text {
                                id: sortSaidLbl
                                anchors.centerIn: parent
                                text: sortSaidBanner.message
                                color: Theme.foreground
                                font.pixelSize: 12
                                font.weight: Font.Medium
                            }
                            Timer { id: sortHideTimer; interval: 1200; onTriggered: sortFadeAnim.start() }
                            NumberAnimation on opacity { id: sortFadeAnim; to: 0.0; duration: 220 }
                        }

                        // Subtle drag-and-drop highlight overlay
                        Rectangle {
                            visible: dropArea.containsDrag
                            anchors.fill: parent
                            anchors.margins: 12
                            radius: Math.max(8, Theme.radius)
                            color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.12)
                            border.width: 2
                            border.color: Theme.accent
                            Text {
                                anchors.centerIn: parent
                                text: "Drop to add to " + (Daemon.currentPath.length ? Daemon.currentPath : "Vault")
                                color: Theme.accent
                                font.pixelSize: 15
                                font.weight: Font.DemiBold
                            }
                        }
                    }

                    // Quiet 28px Bottom Status Bar (recursive folder size for selected item + ? Shortcuts)
                    Rectangle {
                        Layout.fillWidth: true
                        height: 28
                        color: Theme.background
                        Rectangle {
                            anchors.top: parent.top
                            width: parent.width
                            height: 1
                            color: Qt.rgba(Theme.foreground.r, Theme.foreground.g, Theme.foreground.b, 0.08)
                        }
                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: root.pageMargin
                            anchors.rightMargin: root.pageMargin
                            spacing: 12

                            Text {
                                Layout.fillWidth: true
                                elide: Text.ElideRight
                                color: Theme.muted
                                font.pixelSize: 11
                                text: {
                                    const sel = root.selectedEntries();
                                    if (sel.length === 1) {
                                        const it = sel[0];
                                        if (it.is_dir) {
                                            return it.name + "  ·  " + root.formatFolderTooltip(it);
                                        }
                                        return it.name + "  ·  " + Daemon.formatBytes(it.size);
                                    }
                                    if (sel.length > 1) {
                                        return sel.length + " items selected  ·  " + Daemon.formatBytes(root.selectedTotalBytes);
                                    }
                                    const cnt = root.sortedFileEntries.length;
                                    const base = cnt + (cnt === 1 ? " item" : " items");
                                    return root.visibleTotalBytes > 0
                                           ? (base + "  ·  " + Daemon.formatBytes(root.visibleTotalBytes))
                                           : base;
                                }
                            }

                            Item {
                                Layout.preferredWidth: helpHintRow.implicitWidth + 8
                                Layout.preferredHeight: 22
                                Row {
                                    id: helpHintRow
                                    anchors.centerIn: parent
                                    spacing: 5
                                    opacity: helpHintMa.containsMouse ? 1.0 : 0.70
                                    Glyph {
                                        anchors.verticalCenter: parent.verticalCenter
                                        name: "keyboard"
                                        size: 13
                                        color: helpHintMa.containsMouse ? Theme.accent : Theme.muted
                                    }
                                    Text {
                                        anchors.verticalCenter: parent.verticalCenter
                                        text: "? Shortcuts"
                                        color: helpHintMa.containsMouse ? Theme.foreground : Theme.muted
                                        font.pixelSize: 11
                                    }
                                }
                                MouseArea {
                                    id: helpHintMa
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.showHelpOverlay = true
                                }
                            }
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
                                                Rectangle {
                                                    visible: !!modelData.is_blind_anchor
                                                    radius: 6
                                                    color: Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.16)
                                                    implicitWidth: blindLbl.implicitWidth + 10
                                                    implicitHeight: 18
                                                    Text {
                                                        id: blindLbl
                                                        anchors.centerIn: parent
                                                        text: "Blind Anchor"
                                                        color: Theme.accent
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
                        Glyph {
                            name: "trash"
                            size: 34
                            color: Theme.muted
                            opacity: 0.50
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
    } // end settled wrapper

    // === FOLIO-STYLE RIGHT-CLICK & ALT+ENTER CONTEXT MENU ===
    Popup {
        id: fileContextMenu
        padding: 5
        modal: false
        focus: true
        closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
        z: 72

        property var targetItem: null
        readonly property bool hasItem: targetItem !== null
        readonly property bool multiSelected: hasItem && root.selectedPaths.length > 1 && root.selectedPaths.indexOf(targetItem.rel_path) >= 0

        function openAtPoint(item, px, py) {
            targetItem = item;
            const mw = 232;
            const mh = item ? 260 : 180;
            x = Math.max(8, Math.min(root.width - mw - 8, px));
            y = Math.max(8, Math.min(root.height - mh - 8, py));
            open();
        }

        function openNearSelection(item) {
            targetItem = item;
            x = Math.round(root.width * 0.42);
            y = Math.round(root.height * 0.34);
            open();
        }

        background: Rectangle {
            radius: Math.max(8, Theme.radius)
            color: Theme.surface
            border.width: 1
            border.color: Theme.border
        }

        component CtxRow: Rectangle {
            id: ctxRow
            property string glyphName: ""
            property string label: ""
            property string shortcutText: ""
            property bool dangerItem: false
            signal triggered()

            Layout.fillWidth: true
            Layout.preferredHeight: 30
            implicitWidth: 220
            radius: Math.min(6, Math.max(4, Theme.radius))
            color: ctxMa.containsMouse
                   ? (ctxRow.dangerItem
                      ? Qt.rgba(Theme.danger.r, Theme.danger.g, Theme.danger.b, 0.16)
                      : Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14))
                   : "transparent"

            RowLayout {
                anchors.fill: parent
                anchors.leftMargin: 10
                anchors.rightMargin: 10
                spacing: 9
                Glyph {
                    visible: ctxRow.glyphName.length > 0
                    name: ctxRow.glyphName
                    size: 14
                    color: ctxRow.dangerItem ? Theme.danger : (ctxMa.containsMouse ? Theme.accent : Theme.muted)
                }
                Text {
                    text: ctxRow.label
                    color: ctxRow.dangerItem ? Theme.danger : Theme.foreground
                    font.pixelSize: 13
                    Layout.fillWidth: true
                    elide: Text.ElideRight
                }
                Text {
                    visible: ctxRow.shortcutText.length > 0
                    text: ctxRow.shortcutText
                    color: Theme.muted
                    font.family: "monospace"
                    font.pixelSize: 11
                    opacity: 0.78
                }
            }
            MouseArea {
                id: ctxMa
                anchors.fill: parent
                hoverEnabled: true
                cursorShape: Qt.PointingHandCursor
                onClicked: {
                    fileContextMenu.close();
                    ctxRow.triggered();
                }
            }
        }

        contentItem: ColumnLayout {
            spacing: 2

            // Item actions
            CtxRow {
                visible: fileContextMenu.hasItem && !fileContextMenu.multiSelected
                glyphName: (fileContextMenu.targetItem && fileContextMenu.targetItem.is_dir) ? "folder" : "open"
                label: (fileContextMenu.targetItem && fileContextMenu.targetItem.is_dir) ? "Open folder" : "Open"
                shortcutText: "⏎"
                onTriggered: root.openItemDefault(fileContextMenu.targetItem)
            }
            CtxRow {
                visible: fileContextMenu.hasItem && !fileContextMenu.multiSelected && fileContextMenu.targetItem && !fileContextMenu.targetItem.is_dir
                glyphName: "preview"
                label: "Quick Look"
                shortcutText: "Space"
                onTriggered: root.openQuickLook(fileContextMenu.targetItem)
            }
            Rectangle {
                visible: fileContextMenu.hasItem && !fileContextMenu.multiSelected
                Layout.fillWidth: true
                Layout.topMargin: 2
                Layout.bottomMargin: 2
                height: 1
                color: Theme.border
                opacity: 0.65
            }
            CtxRow {
                visible: fileContextMenu.hasItem && !fileContextMenu.multiSelected
                glyphName: "rename"
                label: "Rename"
                shortcutText: "F2"
                onTriggered: root.startRename(fileContextMenu.targetItem)
            }
            CtxRow {
                visible: fileContextMenu.hasItem
                glyphName: "move"
                label: fileContextMenu.multiSelected ? ("Move " + root.selectedPaths.length + " items…") : "Move to folder…"
                onTriggered: fileContextMenu.multiSelected ? root.startMoveSelected() : root.startMove(fileContextMenu.targetItem)
            }
            CtxRow {
                visible: fileContextMenu.hasItem && !fileContextMenu.multiSelected
                glyphName: "copy"
                label: "Copy path"
                shortcutText: "Ctrl+Shift+C"
                onTriggered: {
                    const abs = Daemon.driveItemAbsPath(fileContextMenu.targetItem.rel_path);
                    if (abs) Daemon.copyText(abs);
                }
            }
            Rectangle {
                visible: fileContextMenu.hasItem
                Layout.fillWidth: true
                Layout.topMargin: 2
                Layout.bottomMargin: 2
                height: 1
                color: Theme.border
                opacity: 0.65
            }
            CtxRow {
                visible: fileContextMenu.hasItem
                glyphName: "trash"
                label: fileContextMenu.multiSelected ? ("Move " + root.selectedPaths.length + " items to Trash") : "Move to Trash"
                shortcutText: "Del"
                dangerItem: true
                onTriggered: fileContextMenu.multiSelected ? root.startDeleteSelected() : root.startDelete(fileContextMenu.targetItem)
            }

            // Empty-space Vault actions
            CtxRow {
                visible: !fileContextMenu.hasItem
                glyphName: "folder-plus"
                label: "New folder"
                shortcutText: "Ctrl+Shift+N"
                onTriggered: {
                    root.showNewFolderBar = true;
                    inlineFolderName.text = "";
                    inlineFolderName.forceActiveFocus();
                }
            }
            CtxRow {
                visible: !fileContextMenu.hasItem
                glyphName: "folder"
                label: "Include folder…"
                onTriggered: root.openFolderPicker()
            }
            CtxRow {
                visible: !fileContextMenu.hasItem
                glyphName: "upload"
                label: "Include files…"
                onTriggered: Daemon.pickAndImportFiles()
            }
            Rectangle {
                visible: !fileContextMenu.hasItem
                Layout.fillWidth: true
                Layout.topMargin: 2
                Layout.bottomMargin: 2
                height: 1
                color: Theme.border
                opacity: 0.65
            }
            CtxRow {
                visible: !fileContextMenu.hasItem
                glyphName: "refresh"
                label: "Sync now"
                shortcutText: "F5"
                onTriggered: {
                    Daemon.refreshFiles();
                    if (Daemon.trustedPeers.length > 0) Daemon.syncNow();
                }
            }
            CtxRow {
                visible: !fileContextMenu.hasItem
                glyphName: "open"
                label: "Open ~/Valise"
                onTriggered: Daemon.openVaultFolder()
            }
        }
    }

    // === COMPACT SORT ORDER POPUP ===
    Popup {
        id: sortPopup
        padding: 5
        modal: false
        focus: true
        closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
        z: 72

        function openBelow(btn) {
            const pt = btn.mapToItem(root.contentItem, 0, btn.height + 6);
            x = Math.max(12, Math.min(root.width - 178, pt.x - 134));
            y = Math.max(12, Math.min(root.height - 120, pt.y));
            open();
        }

        background: Rectangle {
            radius: Math.max(8, Theme.radius)
            color: Theme.surface
            border.width: 1
            border.color: Theme.border
        }

        contentItem: ColumnLayout {
            spacing: 2
            Repeater {
                model: [
                    { key: "name", label: "Name" },
                    { key: "modified", label: "Modified" },
                    { key: "size", label: "Size" }
                ]
                delegate: Rectangle {
                    required property var modelData
                    readonly property bool active: root.sortField === modelData.key
                    Layout.fillWidth: true
                    Layout.preferredHeight: 30
                    implicitWidth: 162
                    radius: Math.min(6, Math.max(4, Theme.radius))
                    color: active
                           ? Qt.rgba(Theme.accent.r, Theme.accent.g, Theme.accent.b, 0.14)
                           : (sortRowMa.containsMouse ? Theme.surfaceAlt : "transparent")
                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 10
                        anchors.rightMargin: 10
                        spacing: 8
                        Text {
                            text: modelData.label
                            color: active ? Theme.accent : Theme.foreground
                            font.pixelSize: 13
                            font.weight: active ? Font.DemiBold : Font.Normal
                            Layout.fillWidth: true
                        }
                        Text {
                            visible: active
                            text: root.sortAsc ? "↑" : "↓"
                            color: Theme.accent
                            font.pixelSize: 12
                            font.weight: Font.Bold
                        }
                    }
                    MouseArea {
                        id: sortRowMa
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: {
                            root.toggleSort(modelData.key);
                            sortPopup.close();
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
                                    Rectangle {
                                        visible: Daemon.vaultKeyFingerprint.length > 0
                                        Layout.fillWidth: true
                                        height: 1
                                        color: Theme.border
                                        opacity: 0.6
                                    }
                                    RowLayout {
                                        visible: Daemon.vaultKeyFingerprint.length > 0
                                        Layout.fillWidth: true
                                        Text { text: "Vault Key"; color: Theme.muted; font.pixelSize: 12 }
                                        Item { Layout.fillWidth: true }
                                        Text {
                                            text: Daemon.vaultKeyFingerprint
                                            color: Theme.accent
                                            font.family: "monospace"
                                            font.pixelSize: 11
                                        }
                                        ActionBtn {
                                            subtle: true
                                            text: "Copy"
                                            onClicked: Daemon.copyText(Daemon.vaultKeyFingerprint)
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

    // === INSTANT QUICK LOOK PREVIEW OVERLAY (Space: images, text/Markdown/code, PDFs) ===
    QuickLookOverlay {
        fileEntries: root.quickLookFiles
        fileIndex: root.quickLookIndex
        onClosed: {
            root.quickLookIndex = -1;
            vaultKeyScope.forceActiveFocus();
        }
        onOpenRequested: function(relPath) {
            Daemon.openDriveItem(relPath);
        }
    }

    // === FOLIO-STYLE KEYBOARD SHORTCUTS OVERLAY (?) ===
    HelpOverlay {
        visible: root.showHelpOverlay
        onDismissed: {
            root.showHelpOverlay = false;
            vaultKeyScope.forceActiveFocus();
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
                            Glyph { name: "folder"; size: 15; color: Theme.accent }
                            Text {
                                text: modelData.length === 0 ? "Vault (Root)" : modelData.replace(/\//g, " / ")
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
                                    Glyph {
                                        name: "folder"
                                        size: 14
                                        color: activePlace ? Theme.accent : Theme.muted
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

                                    Glyph {
                                        name: isSel ? "check" : "folder"
                                        size: 14
                                        color: Theme.accent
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
