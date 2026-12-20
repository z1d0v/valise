import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import Valise

// Quiet, grouped keyboard shortcuts sheet (?) inspired by Folio.
Rectangle {
    id: overlay

    signal dismissed()

    anchors.fill: parent
    color: Qt.rgba(0, 0, 0, 0.58)
    focus: visible
    z: 80

    Keys.onEscapePressed: overlay.dismissed()
    Keys.onPressed: function(ev) {
        if (ev.text === "?") {
            overlay.dismissed();
            ev.accepted = true;
        }
    }

    MouseArea {
        anchors.fill: parent
        onClicked: overlay.dismissed()
    }

    readonly property var groups: [
        {
            title: "NAVIGATION",
            rows: [
                { label: "Move selection", keys: ["↑", "↓"] },
                { label: "Open folder or file", keys: ["⏎"] },
                { label: "Into folder / parent folder", keys: ["→", "←"] },
                { label: "Parent folder", keys: ["Backspace"] },
                { label: "Back / Forward", keys: ["Alt + ←", "Alt + →"] },
                { label: "First / Last item", keys: ["Home", "End"] },
                { label: "Filter current folder", keys: ["Type a name"] },
                { label: "Search folder & below", keys: ["/", "Ctrl + F"] }
            ]
        },
        {
            title: "SELECTION & ACTIONS",
            rows: [
                { label: "Select range", keys: ["Shift + ↑↓", "Shift + Click"] },
                { label: "Add / remove item", keys: ["Ctrl + Click", "Ctrl + Space"] },
                { label: "Select with rectangle", keys: ["Drag empty space"] },
                { label: "Select all / Clear", keys: ["Ctrl + A", "Esc"] },
                { label: "Quick Look preview", keys: ["Space"] },
                { label: "Context menu", keys: ["Right-click", "Alt + ⏎"] },
                { label: "Rename", keys: ["F2"] },
                { label: "Copy full path", keys: ["Ctrl + Shift + C"] },
                { label: "Move to Trash", keys: ["Delete"] }
            ]
        },
        {
            title: "VAULT & APP",
            rows: [
                { label: "New folder", keys: ["Ctrl + Shift + N"] },
                { label: "Sync now", keys: ["F5"] },
                { label: "Vault / Pairing / Trash", keys: ["Ctrl + 1", "2", "3"] },
                { label: "Settings", keys: ["Ctrl + ,"] },
                { label: "Toggle shortcuts", keys: ["?"] }
            ]
        }
    ]

    Rectangle {
        anchors.centerIn: parent
        width: Math.min(720, parent.width - 48)
        height: Math.min(540, parent.height - 56)
        radius: Math.max(8, Theme.radius)
        color: Theme.surface
        border.width: 1
        border.color: Theme.border
        clip: true

        MouseArea { anchors.fill: parent }

        ColumnLayout {
            anchors.fill: parent
            anchors.margins: 22
            spacing: 14

            RowLayout {
                Layout.fillWidth: true
                Text {
                    text: "Keyboard shortcuts"
                    color: Theme.foreground
                    font.pixelSize: 16
                    font.weight: Font.DemiBold
                    Layout.fillWidth: true
                }
                Text {
                    text: "Esc or ? to close"
                    color: Theme.muted
                    font.pixelSize: 12
                }
            }

            Rectangle { Layout.fillWidth: true; Layout.preferredHeight: 1; color: Theme.border; opacity: 0.7 }

            ScrollView {
                id: helpScroll
                Layout.fillWidth: true
                Layout.fillHeight: true
                clip: true
                contentWidth: availableWidth

                GridLayout {
                    width: helpScroll.availableWidth
                    columns: overlay.width >= 680 ? 2 : 1
                    columnSpacing: 28
                    rowSpacing: 18

                    Repeater {
                        model: overlay.groups
                        delegate: ColumnLayout {
                            required property var modelData
                            Layout.fillWidth: true
                            Layout.alignment: Qt.AlignTop
                            spacing: 6

                            Text {
                                text: modelData.title
                                color: Theme.accent
                                font.pixelSize: 11
                                font.weight: Font.DemiBold
                                font.letterSpacing: 1.2
                                Layout.bottomMargin: 2
                            }

                            Repeater {
                                model: modelData.rows
                                delegate: RowLayout {
                                    required property var modelData
                                    Layout.fillWidth: true
                                    spacing: 10
                                    Text {
                                        text: modelData.label
                                        color: Theme.foreground
                                        font.pixelSize: 13
                                        elide: Text.ElideRight
                                        Layout.fillWidth: true
                                    }
                                    Row {
                                        spacing: 4
                                        Repeater {
                                            model: modelData.keys
                                            delegate: Rectangle {
                                                required property string modelData
                                                radius: Math.min(5, Math.max(3, Theme.radius))
                                                color: Theme.background
                                                border.width: 1
                                                border.color: Theme.border
                                                implicitWidth: keyLbl.implicitWidth + 12
                                                implicitHeight: 22
                                                Text {
                                                    id: keyLbl
                                                    anchors.centerIn: parent
                                                    text: modelData
                                                    color: Theme.muted
                                                    font.family: "monospace"
                                                    font.pixelSize: 11
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
