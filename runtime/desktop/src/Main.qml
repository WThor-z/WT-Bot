import QtQuick
import QtQuick.Layouts
import QtQuick.Controls
import QtQuick.Controls.Material

ApplicationWindow {
    id: win
    visible: true
    title: "WT-Bot Runtime"
    width: 808; height: 510
    minimumWidth: 808; minimumHeight: 510
    maximumWidth: 808; maximumHeight: 510
    color: "#131720"
    Material.theme: Material.Dark
    Material.accent: appearance.accent
    Material.roundedScale: appearance.radius
    font.family: "Noto Sans CJK SC"
    font.pixelSize: 14

    readonly property var runtimeInfo: backend.info
    readonly property bool online: win.runtimeInfo.activeWork !== undefined
    readonly property bool ready: online && (win.runtimeInfo.route === "online" || !!win.runtimeInfo.host)
    readonly property bool canEnroll: online && !backend.busy && !runtimeInfo.activeWork &&
        (!runtimeInfo.route || !!runtimeInfo.enrolled)
    readonly property bool pairing: backend.qr.length > 0
    readonly property color bright: "#eef2fa"
    readonly property color muted: "#a8b3c8"
    readonly property color mint: "#6adcc0"
    readonly property color accent: appearance.accent
    readonly property color divider: "#2c3546"

    Connections {
        target: backend
        function onActivated() { win.showNormal(); win.raise(); win.requestActivate() }
    }
    component Caption: Text {
        textFormat: Text.PlainText
        color: win.bright
        font.family: win.font.family
        font.pixelSize: 14
        verticalAlignment: Text.AlignVCenter
    }
    component ActionButton: Button {
        id: control
        property bool primary: false
        implicitHeight: 42
        topInset: 0; bottomInset: 0
        horizontalPadding: 17
        font.pixelSize: 14
        font.weight: Font.DemiBold
        opacity: enabled ? 1 : 0.5
        contentItem: Caption {
            text: control.text
            font: control.font
            horizontalAlignment: Text.AlignHCenter
            color: control.primary ? (0.21 * win.accent.r + 0.72 * win.accent.g + 0.07 * win.accent.b > 0.55 ? "#10141d" : "white") : win.bright
        }
        background: Rectangle {
            color: control.primary ? (control.down ? Qt.darker(win.accent,1.16) : control.hovered ?
                Qt.lighter(win.accent,1.12) : win.accent) : control.hovered ? "#2c3648" : "#202836"
            radius: appearance.radius
            border.width: control.visualFocus ? 2 : 1
            border.color: control.visualFocus ? win.bright : control.primary ? color : "#354057"
        }
    }
    component Stat: ColumnLayout {
        property string label
        property string value
        property color ink: win.bright
        Layout.fillWidth: true
        spacing: 3
        Caption { text: parent.label; color: win.muted; font.pixelSize: 13 }
        Caption {
            text: parent.value
            color: parent.ink
            font.pixelSize: 16
            font.weight: Font.Medium
            elide: Text.ElideRight
            Layout.fillWidth: true
        }
    }
    component Rule: Rectangle {
        Layout.fillWidth: true
        implicitHeight: 1
        color: win.divider
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: 28
        spacing: 20
        LayoutMirroring.enabled: Qt.application.layoutDirection === Qt.RightToLeft
        LayoutMirroring.childrenInherit: true
        RowLayout {
            spacing: 12
            Image { source: "qrc:/logo.svg"; sourceSize: Qt.size(44,44) }
            Caption {
                text: "WT-Bot Runtime"
                font.pixelSize: 22
                font.weight: Font.Bold
                Layout.fillWidth: true
            }
            Rectangle { implicitWidth: 8; implicitHeight: 8; radius: 4; color: win.online ? win.mint : win.muted }
            Caption {
                text: backend.busy && !win.online ? qsTr("Starting…") : win.online ? qsTr("Running") : qsTr("Stopped")
                color: win.online ? win.mint : win.muted
            }
            ActionButton {
                text: win.online ? qsTr("Stop service") : qsTr("Start service")
                objectName: "toggle"
                primary: !win.online
                enabled: !backend.busy
                Layout.leftMargin: 8
                onClicked: win.online ? stopDialog.open() : backend.setRunning(true)
            }
        }
        Rule {}
        RowLayout {
            spacing: 32
            Layout.fillHeight: true
            ColumnLayout {
                Layout.preferredWidth: 346
                Layout.fillHeight: true
                spacing: 12
                RowLayout {
                    Layout.fillWidth: true
                    spacing: 6
                    Stat {
                        label: qsTr("Phone connection")
                        value: !win.online ? "—" : win.runtimeInfo.route === "online" ? qsTr("Public relay connected") :
                            win.runtimeInfo.route === "denied" ? qsTr("Relay access denied") :
                            win.runtimeInfo.host ? qsTr("LAN · %1").arg(win.runtimeInfo.host) :
                            win.runtimeInfo.route ? qsTr("Reconnecting to relay…") : qsTr("Local only")
                        ink: win.ready ? win.mint : win.muted
                    }
                    ActionButton {
                        objectName: "enroll"
                        visible: win.online && (!win.runtimeInfo.route || !!win.runtimeInfo.enrolled)
                        text: win.runtimeInfo.enrolled ? qsTr("Change relay") : qsTr("Join relay")
                        enabled: win.canEnroll
                        onClicked: enrollDialog.open()
                    }
                }
                Rule {}
                RowLayout {
                    Layout.fillWidth: true
                    Stat {
                        label: qsTr("Available models")
                        value: !win.online ? "—" : win.runtimeInfo.models || qsTr("None configured")
                    }
                    ActionButton {
                        objectName: "configureModel"
                        text: qsTr("Model settings")
                        enabled: !backend.busy
                        onClicked: backend.openModels()
                    }
                }
                Rule {}
                RowLayout {
                    spacing: 8
                    Stat { label: qsTr("Paired phones"); value: String(win.runtimeInfo.devices ?? "—") }
                    Stat { label: qsTr("Active jobs"); value: String(win.runtimeInfo.activeWork ?? "—") }
                }
                Rule {}
                Stat {
                    label: qsTr("Model worker")
                    value: !win.online ? "—" : win.runtimeInfo.workerPid ? qsTr("Running · PID %1").arg(win.runtimeInfo.workerPid) : qsTr("Idle · starts on demand")
                }
                Item { Layout.fillHeight: true }
                ActionButton {
                    objectName: "apk"
                    text: qsTr("Open Android APK folder")
                    Layout.fillWidth: true
                    onClicked: backend.openApk()
                }
            }
            Rectangle {
                Layout.preferredWidth: 374
                Layout.fillHeight: true
                Layout.fillWidth: true
                color: "#1c2331"
                radius: appearance.radius
                border.color: win.divider
                ColumnLayout {
                    visible: !win.pairing
                    anchors.fill: parent
                    anchors.margins: 22
                    spacing: 7
                    Caption { text: qsTr("Pair a phone"); font.pixelSize: 20; font.weight: Font.DemiBold }
                    Caption {
                        text: qsTr("Open Settings → Desktop Runtime in WT-Bot on Android, then scan the code.")
                        color: win.muted
                        wrapMode: Text.WordWrap
                        lineHeight: 1.18
                        Layout.fillWidth: true
                    }
                    Item {
                        Layout.fillHeight: true
                        Layout.fillWidth: true
                        Row {
                            anchors.centerIn: parent
                            spacing: 11
                            Rectangle {
                                width: 80; height: 51
                                y: 4
                                radius: 5; border.width: 2; border.color: win.accent; color: "transparent"
                                Image { source: "qrc:/logo.svg"; sourceSize: Qt.size(30,30); anchors.centerIn: parent }
                                Rectangle { anchors.top: parent.bottom; anchors.horizontalCenter: parent.horizontalCenter; width: 3; height: 7; color: win.accent }
                                Rectangle { anchors.top: parent.bottom; anchors.topMargin: 7; anchors.horizontalCenter: parent.horizontalCenter; width: 31; height: 2; color: win.accent }
                            }
                            Repeater {
                                model: 4
                                Rectangle {
                                    width: 4; height: 4; radius: 2; y: 30
                                    opacity: 0.38 + index * 0.19
                                    color: win.mint
                                }
                            }
                            Rectangle {
                                width: 34; height: 63; radius: 6; border.width: 2; border.color: win.mint; color: "transparent"
                                Rectangle { anchors.centerIn: parent; width: 8; height: 8; radius: 4; color: win.mint }
                                Rectangle { anchors.bottom: parent.bottom; anchors.bottomMargin: 5; anchors.horizontalCenter: parent.horizontalCenter; width: 12; height: 2; color: win.mint }
                            }
                        }
                    }
                    CheckBox {
                        id: manage
                        text: qsTr("Allow this phone to manage bots")
                        enabled: !backend.busy
                        font.pixelSize: 14
                        leftPadding: 0
                        Layout.fillWidth: true
                    }
                    ActionButton {
                        text: qsTr("Generate QR code")
                        objectName: "pair"
                        primary: true
                        enabled: win.ready && !backend.busy
                        Layout.fillWidth: true
                        onClicked: backend.pair(manage.checked)
                    }
                }
                ColumnLayout {
                    visible: win.pairing
                    anchors.fill: parent
                    anchors.margins: 14
                    spacing: 8
                    Image {
                        Layout.alignment: Qt.AlignHCenter
                        Layout.preferredWidth: 222; Layout.preferredHeight: 222
                        objectName: "code"
                        smooth: false; cache: false
                        source: backend.qr
                    }
                    Caption {
                        text: (manage.checked ? qsTr("Bot management · %1 s") : qsTr("Chat only · %1 s")).arg(backend.remaining)
                        Layout.alignment: Qt.AlignHCenter
                        color: win.muted
                    }
                    RowLayout {
                        ActionButton {
                            text: copied.running ? qsTr("Copied") : qsTr("Copy code")
                            Layout.fillWidth: true
                            onClicked: { backend.copyInvite(); copied.restart() }
                            Timer { id: copied; interval: 2000 }
                        }
                        ActionButton { text: qsTr("Hide"); Layout.fillWidth: true; onClicked: backend.hideInvite() }
                    }
                }
            }
        }
        Caption {
            text: backend.error || (win.online ? qsTr("Service stays active after closing. Reopen it from the system tray.") : qsTr("Start the service to connect a phone."))
            Layout.fillWidth: true
            color: backend.error ? "#ff9b9b" : win.muted
            font.pixelSize: 13
            wrapMode: Text.WordWrap
        }
    }
    Dialog {
        id: enrollDialog
        objectName: "enrollDialog"
        implicitWidth: 495
        modal: true
        anchors.centerIn: parent
        background: Rectangle { color: "#1c2331"; border.color: "#3a4559"; radius: 14 }
        Overlay.modal: Rectangle { color: "#a0080d15" }
        header: Caption {
            text: qsTr("Relay invitation")
            leftPadding: 24; topPadding: 21; bottomPadding: 8
            font.pixelSize: 20; font.weight: Font.DemiBold
        }
        onOpened: relayCode.forceActiveFocus()
        onClosed: relayCode.clear()
        contentItem: ColumnLayout {
            spacing: 12
            Caption {
                text: qsTr("Paste an invitation from a trusted operator. Check the address before connecting.")
                Layout.fillWidth: true
                wrapMode: Text.WordWrap
            }
            TextField {
                id: relayCode
                objectName: "relayCode"
                placeholderText: "wtrelay1.…"
                echoMode: TextInput.Password
                maximumLength: 8193
                Layout.fillWidth: true
                Layout.preferredWidth: 420
                selectByMouse: true
            }
            Caption {
                id: endpoint
                property string address: backend.relayEndpoint(relayCode.text)
                text: address || (relayCode.text ? qsTr("Invalid relay invitation") : "")
                color: address ? win.mint : "#ff9b9b"
                Layout.fillWidth: true
                Layout.maximumHeight: 86
                wrapMode: Text.WrapAnywhere
                clip: true
            }
            Caption {
                text: win.runtimeInfo.enrolled ?
                    qsTr("This replaces the relay and restarts the service. Update remote access or pair phones again.") :
                    qsTr("The service will restart. Pair your phone once connected.")
                color: win.muted
                Layout.fillWidth: true
                wrapMode: Text.WordWrap
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                ActionButton { text: qsTr("Cancel"); onClicked: enrollDialog.close() }
                ActionButton {
                    objectName: "redeem"
                    text: qsTr("Connect and restart")
                    enabled: win.canEnroll && !!endpoint.address && endpoint.contentHeight <= 86
                    primary: true
                    onClicked: { backend.enroll(relayCode.text); enrollDialog.close() }
                }
            }
        }
    }
    Dialog {
        id: stopDialog
        implicitWidth: 470
        modal: true
        anchors.centerIn: parent
        title: qsTr("Stop the desktop service?")
        contentItem: Caption { wrapMode: Text.WordWrap; text: qsTr("Phones will disconnect. Existing conversations are kept.") }
        footer: DialogButtonBox {
            Button { text: qsTr("Cancel"); DialogButtonBox.buttonRole: DialogButtonBox.RejectRole }
            Button { text: qsTr("Stop service"); DialogButtonBox.buttonRole: DialogButtonBox.AcceptRole }
        }
        onAccepted: backend.setRunning(false)
    }
    Dialog {
        id: help
        implicitWidth: 320
        anchors.centerIn: parent
        modal: true
        title: qsTr("Shortcuts")
        contentItem: Caption { text: qsTr("Space    Generate or hide code\nCtrl+R    Refresh\nQ    Close window\n?    Shortcuts") }
    }
    Shortcut { enabled: !enrollDialog.visible; sequence: "?"; context: Qt.ApplicationShortcut; onActivated: help.open() }
    Shortcut { enabled: !enrollDialog.visible; sequence: "Q"; context: Qt.ApplicationShortcut; onActivated: win.close() }
    Shortcut { sequence: "Ctrl+R"; context: Qt.ApplicationShortcut; onActivated: backend.refresh() }
    Shortcut {
        sequence: "Space"; context: Qt.ApplicationShortcut
        enabled: !enrollDialog.visible && !stopDialog.visible && !help.visible && !backend.busy
        onActivated: win.pairing ? backend.hideInvite() : win.ready ? backend.pair(manage.checked) : backend.refresh()
    }
}
