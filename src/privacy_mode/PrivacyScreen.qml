import QtQuick
import org.kde.layershell as Layer

Window {
    id: root
    required property var targetScreen
    property bool locking: false
    readonly property bool chinese: Qt.locale().name.startsWith("zh")
    flags: Qt.FramelessWindowHint | Qt.WindowDoesNotAcceptFocus | Qt.WindowTransparentForInput
    color: "#0a101b"
    Layer.Window.screen: targetScreen
    Layer.Window.wantsToBeOnActiveScreen: false
    Layer.Window.scope: "rustdesk-privacy"
    Layer.Window.layer: Layer.Window.LayerOverlay
    Layer.Window.anchors: Layer.Window.AnchorLeft | Layer.Window.AnchorRight
                        | Layer.Window.AnchorTop | Layer.Window.AnchorBottom
    Layer.Window.exclusionZone: -1
    Layer.Window.keyboardInteractivity: Layer.Window.KeyboardInteractivityNone

    Rectangle {
        anchors.fill: parent
        gradient: Gradient {
            GradientStop { position: 0; color: "#101f36" }
            GradientStop { position: 1; color: "#080e19" }
        }
    }

    Column {
        anchors.centerIn: parent
        spacing: 18
        scale: Math.min(1, root.width / 560, root.height / 400)

        Rectangle {
            anchors.horizontalCenter: parent.horizontalCenter
            width: 92; height: width; radius: 46
            color: "#142f50"; border.color: "#24507d"
            Rectangle {
                anchors.centerIn: parent
                anchors.verticalCenterOffset: -8
                width: 30; height: 32; radius: 15
                color: "transparent"; border.color: "#99d7ff"; border.width: 4
            }
            Rectangle {
                anchors.centerIn: parent
                anchors.verticalCenterOffset: 9
                width: 44; height: 32; radius: 7
                color: "#99d7ff"
                Rectangle {
                    anchors.centerIn: parent
                    width: 5; height: 12; radius: 3
                    color: "#142f50"
                }
            }
        }
        Text {
            anchors.horizontalCenter: parent.horizontalCenter
            text: root.locking
                  ? (root.chinese ? "正在锁定电脑" : "Locking computer")
                  : (root.chinese ? "隐私模式已开启" : "Privacy mode is on")
            font.pixelSize: 32; font.weight: Font.DemiBold
            color: "#f3f8ff"
        }
        Text {
            anchors.horizontalCenter: parent.horizontalCenter
            text: root.locking
                  ? (root.chinese ? "远程会话已结束，正在等待系统确认锁屏。" : "Remote session ended. Waiting for the screen to lock.")
                  : (root.chinese ? "RustDesk 远程会话正在进行，本机画面已遮挡。" : "RustDesk is sharing this desktop remotely.")
            font.pixelSize: 17; color: "#c2d4eb"
        }
        Text {
            anchors.horizontalCenter: parent.horizontalCenter
            text: root.chinese ? "本机键鼠仍可操作，请勿输入。按 Meta + L 锁定电脑。"
                               : "Local input is active. Press Meta + L to lock this computer."
            font.pixelSize: 14; color: "#94acc9"
        }
    }
}
