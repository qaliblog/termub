/*
 * Copyright (C) 2013-2017 Canonical Ltd.
 * Copyright (C) 2020 UBports Foundation
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; version 3.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

import QtQuick 2.15
import QtQml 2.15
import Lomiri.Components 1.3
import Lomiri.Layouts 1.0
import QtMir.Application 0.1
import Lomiri.Indicators 0.1
import Utils 0.1
import Lomiri.ApplicationMenu 0.1

import QtQuick.Window 2.2
import Qt.labs.settings 1.0

import "../ApplicationMenus"
import "../Components"
import "../Components/PanelState"
import ".."
import "Indicators"

Item {
    id: root

    readonly property real panelHeight: panelArea.y + minimizedPanelHeight
    readonly property bool fullyClosed: indicators.fullyClosed && applicationMenus.fullyClosed

    property real minimizedPanelHeight: units.gu(3)
    property real expandedPanelHeight: units.gu(7)
    property real menuWidth: partialWidth ? units.gu(40) : width
    property alias applicationMenuContentX: __applicationMenus.menuContentX

    property alias applicationMenus: __applicationMenus
    property alias indicators: __indicators
    property bool fullscreenMode: false
    property real panelAreaShowProgress: 1.0
    property bool greeterShown: false
    property bool hasKeyboard: false
    property bool supportsMultiColorLed: true
    property var blurSource : null
    property bool lightMode : false

    // Whether our expanded menus should take up the full width of the panel
    property bool partialWidth: width >= units.gu(60)

    property string mode: "staged"
    property PanelState panelState

    property bool temporarilyShown: false

    // TermUB: host-owned fullscreen/helper-navbar state, mirrored through the
    // shared runtime directory. The guest writes desired actions on tap; the
    // Android host applies them and publishes the authoritative state back.
    property bool termubFullscreen: true
    property bool termubHelperNavbar: true
    property double termubLastActionAt: 0
    readonly property color termubPanelIconColor: theme.palette.normal.backgroundText
    readonly property real termubIconSize: units.gu(1.55)

    function termubBool(value, fallback) {
        if (typeof value === "boolean") return value;
        if (typeof value === "number") return value !== 0;
        var text = String(value).toLowerCase();
        if (text === "true" || text === "1" || text === "yes" || text === "on") return true;
        if (text === "false" || text === "0" || text === "no" || text === "off") return false;
        return fallback;
    }

    function termubPublishAction() {
        termubLastActionAt = Date.now();
        termubActionSettings.setValue("fullscreen", termubFullscreen);
        termubActionSettings.setValue("helper_navbar", termubHelperNavbar);
        termubActionSettings.sync();
    }

    function termubToggleFullscreen() {
        termubFullscreen = !termubFullscreen;
        termubPublishAction();
    }

    function termubToggleHelperNavbar() {
        termubHelperNavbar = !termubHelperNavbar;
        termubPublishAction();
    }

    Settings {
        id: termubStateSettings
        fileName: "/run/termub/topbar-state.ini"
        category: "state"
    }

    Settings {
        id: termubActionSettings
        fileName: "/run/termub/topbar-action.ini"
        category: "action"
    }

    Timer {
        id: termubStatePollTimer
        interval: 400
        repeat: true
        running: true
        triggeredOnStart: true

        onTriggered: {
            // Skip polls briefly after a local tap so the new optimistic icon
            // state does not flicker while the host applies the action.
            if (Date.now() - root.termubLastActionAt < 800) return;
            termubStateSettings.sync();
            var fullscreen = root.termubBool(
                termubStateSettings.value("fullscreen", root.termubFullscreen),
                root.termubFullscreen);
            var helper = root.termubBool(
                termubStateSettings.value("helper_navbar", root.termubHelperNavbar),
                root.termubHelperNavbar);
            if (root.termubFullscreen !== fullscreen) root.termubFullscreen = fullscreen;
            if (root.termubHelperNavbar !== helper) root.termubHelperNavbar = helper;
        }
    }

    function temporarilyShow() {
        temporarilyShown = true
        temporaryShowTimeout.restart()
    }

    Timer {
        id: temporaryShowTimeout
        running: false
        interval: 2000
        onTriggered: {
            temporarilyShown = false
        }
    }

    MouseArea {
        id: backMouseEater
        anchors.fill: parent
        anchors.topMargin: panelHeight
        visible: !indicators.fullyClosed || !applicationMenus.fullyClosed
        enabled: visible
        hoverEnabled: true // should also eat hover events, otherwise they will pass through

        onClicked: {
            __applicationMenus.hide();
            __indicators.hide();
        }
    }

    Binding {
        target: panelState
        restoreMode: Binding.RestoreBinding
        property: "panelHeight"
        value: minimizedPanelHeight
    }

    RegisteredApplicationMenuModel {
        id: registeredMenuModel
        persistentSurfaceId: panelState.focusedPersistentSurfaceId
    }

    QtObject {
        id: d

        property bool revealControls: !greeterShown &&
                                      !applicationMenus.shown &&
                                      !indicators.shown &&
                                      (decorationMouseArea.containsMouse || menuBarLoader.menusRequested)

        // While a window is maximized its own decoration sits under this panel and
        // its control buttons are hidden by Stage.qml. Keep the panel's real
        // window-manager controls (close, minimize, restore-down) always visible
        // in that state instead of revealing them only on hover, so there is a
        // clear restore-down button on touch devices in both orientations.
        property bool showWindowDecorationControls: panelState.decorationsVisible ||
                                                    panelState.decorationsAlwaysVisible

        property bool showPointerMenu: revealControls &&
                                       (panelState.decorationsVisible || mode == "windowed")

        property bool enablePointerMenu: applicationMenus.available &&
                                         applicationMenus.model

        property bool showTouchMenu: !greeterShown &&
                                     !showPointerMenu &&
                                     !showWindowDecorationControls

        property bool enableTouchMenus: showTouchMenu &&
                                        applicationMenus.available &&
                                        applicationMenus.model
    }

    Item {
        id: panelArea
        objectName: "panelArea"

        anchors.fill: parent

        transform: Translate {
            y: indicators.state === "initial"
                ? (1.0 - panelAreaShowProgress) * - minimizedPanelHeight
                : 0
        }

        BorderImage {
            id: indicatorsDropShadow
            anchors {
                fill: __indicators
                margins: -units.gu(1)
            }
            visible: !__indicators.fullyClosed
            source: "graphics/rectangular_dropshadow.sci"
        }

        BorderImage {
            id: appmenuDropShadow
            anchors {
                fill: __applicationMenus
                margins: -units.gu(1)
            }
            visible: !__applicationMenus.fullyClosed
            source: "graphics/rectangular_dropshadow.sci"
        }

        BorderImage {
            id: panelDropShadow
            anchors {
                fill: panelAreaBackground
                bottomMargin: -units.gu(1)
            }
            visible: panelState.dropShadow
            source: "graphics/rectangular_dropshadow.sci"
        }

        Rectangle {
            id: panelAreaBackground
            color: callHint.visible ? theme.palette.normal.activity :
                       (root.lightMode ? "#FFFFFF" : "#000000")
            anchors {
                top: parent.top
                left: parent.left
                right: parent.right
            }
            height: minimizedPanelHeight

            Behavior on color { ColorAnimation { duration: LomiriAnimation.FastDuration } }
        }

        MouseArea {
            id: decorationMouseArea
            objectName: "windowControlArea"
            anchors {
                left: parent.left
                right: parent.right
            }
            height: minimizedPanelHeight
            hoverEnabled: !__indicators.shown
            onClicked: {
                if (callHint.visible) {
                    callHint.showLiveCall();
                }
            }

            onPressed: {
                if (!callHint.visible) {
                    // let it fall through to the window decoration of the maximized window behind, if any
                    mouse.accepted = false;
                }
                var menubar = menuBarLoader.item;
                if (menubar) {
                    menubar.invokeMenu(mouse);
                }
            }

            Row {
                anchors.fill: parent
                spacing: units.gu(2)

                // WindowControlButtons inside the mouse area, otherwise QML doesn't grok nested hover events :/
                // cf. https://bugreports.qt.io/browse/QTBUG-32909
                WindowControlButtons {
                    id: windowControlButtons
                    objectName: "panelWindowControlButtons"
                    height: indicators.minimizedPanelHeight
                    opacity: d.showWindowDecorationControls ? 1 : 0
                    visible: opacity != 0
                    Behavior on opacity { LomiriNumberAnimation { duration: LomiriAnimation.SnapDuration } }

                    active: panelState.decorationsVisible || panelState.decorationsAlwaysVisible
                    windowIsMaximized: true
                    onCloseClicked: panelState.closeClicked()
                    onMinimizeClicked: panelState.minimizeClicked()
                    onMaximizeClicked: panelState.restoreClicked()
                    closeButtonShown: panelState.closeButtonShown
                }

                Loader {
                    id: menuBarLoader
                    objectName: "menuBarLoader"
                    height: parent.height
                    enabled: d.enablePointerMenu
                    opacity: d.showPointerMenu ? 1 : 0
                    visible: opacity != 0
                    Behavior on opacity { LomiriNumberAnimation { duration: LomiriAnimation.SnapDuration } }
                    active: d.showPointerMenu && !callHint.visible

                    width: parent.width - windowControlButtons.width - units.gu(2) - __indicators.barWidth

                    readonly property bool menusRequested: menuBarLoader.item ? menuBarLoader.item.showRequested : false

                    sourceComponent: MenuBar {
                        id: bar
                        objectName: "menuBar"
                        anchors.left: menuBarLoader ? menuBarLoader.left : undefined
                        anchors.margins: units.gu(1)
                        height: menuBarLoader.height
                        enableKeyFilter: valid && panelState.decorationsVisible
                        lomiriMenuModel: __applicationMenus.model
                        panelState: root.panelState

                        Connections {
                            target: __applicationMenus
                            function onShownChanged() { bar.dismiss(); }
                        }

                        Connections {
                            target: __indicators
                            function onShownChanged() { bar.dismiss(); }
                        }

                        onDoubleClicked: panelState.restoreClicked()
                        onPressed: mouse.accepted = false // let the parent mouse area handle this, so it can both unsnap window and show menu
                    }
                }
            }

            ActiveCallHint {
                id: callHint
                objectName: "callHint"

                anchors.centerIn: parent
                height: minimizedPanelHeight

                visible: active && indicators.state == "initial" && __applicationMenus.state == "initial"
                greeterShown: root.greeterShown
            }
        }

        PanelMenu {
            id: __applicationMenus

            x: menuContentX
            model: registeredMenuModel.model
            width: root.menuWidth
            overFlowWidth: width
            minimizedPanelHeight: root.minimizedPanelHeight
            expandedPanelHeight: root.expandedPanelHeight
            openedHeight: root.height
            alignment: Qt.AlignLeft
            enableHint: !callHint.active && !fullscreenMode
            showOnClick: false
            panelColor: panelAreaBackground.color
            blurSource: root.blurSource
            blurRect: Qt.rect(x,
                              0,
                              root.width,
                              root.height)
            lightMode: root.lightMode

            onShowTapped: {
                if (callHint.active) {
                    callHint.showLiveCall();
                }
            }

            hideRow: !expanded
            rowItemDelegate: ActionItem {
                id: actionItem
                property int ownIndex: index
                objectName: "appMenuItem"+index
                enabled: model.sensitive

                width: _title.width + units.gu(2)
                height: parent.height

                action: Action {
                    text: model.label.replace("_", "&")
                }

                Label {
                    id: _title
                    anchors.centerIn: parent
                    text: actionItem.text
                    horizontalAlignment: Text.AlignLeft
                    color: enabled ? theme.palette.normal.backgroundText : theme.palette.disabled.backgroundText
                }
            }

            pageDelegate: PanelMenuPage {
                readonly property bool isCurrent: modelIndex == __applicationMenus.currentMenuIndex
                onIsCurrentChanged: {
                    if (isCurrent && menuModel) {
                        menuModel.aboutToShow(modelIndex);
                    }
                }

                menuModel: __applicationMenus.model
                submenuIndex: modelIndex

                factory: ApplicationMenuItemFactory {
                    rootModel: __applicationMenus.model
                }
            }

            enabled: d.enableTouchMenus
            opacity: d.showTouchMenu ? 1 : 0
            visible: opacity != 0
            clip: true
            Behavior on opacity { LomiriNumberAnimation { duration: LomiriAnimation.SnapDuration } }

            onEnabledChanged: {
                if (!enabled) hide();
            }
        }

        Item {
            id: panelTitleHolder
            anchors {
                left: parent.left
                // Leave room for the always-visible window controls (close,
                // minimize, restore-down) while a window is maximized.
                leftMargin: units.gu(1) + (d.showWindowDecorationControls && windowControlButtons.visible
                                           ? windowControlButtons.width + units.gu(2) : 0)
                right: __indicators.left
                rightMargin: units.gu(1)
            }
            height: root.minimizedPanelHeight

            Label {
                id: rowLabel
                anchors {
                    left: parent.left
                    right: root.partialWidth ? parent.right : parent.left
                    rightMargin: touchMenuIcon.width
                }
                objectName: "panelTitle"
                height: root.minimizedPanelHeight
                verticalAlignment: Text.AlignVCenter
                elide: Text.ElideRight
                maximumLineCount: 1
                fontSize: "medium"
                font.weight: Font.Medium
                color: theme.palette.selected.backgroundText
                text: (root.partialWidth && !callHint.visible) ? panelState.title : ""
                opacity: __applicationMenus.visible && !__applicationMenus.expanded
                Behavior on opacity { NumberAnimation { duration: LomiriAnimation.SnapDuration } }
                visible: opacity !== 0
            }

            Icon {
                id: touchMenuIcon
                objectName: "touchMenuIcon"
                anchors {
                    left: parent.left
                    leftMargin: rowLabel.contentWidth + units.dp(2)
                    verticalCenter: parent.verticalCenter
                }
                width: units.gu(2)
                height: units.gu(2)
                name: "down"
                color: theme.palette.normal.backgroundText
                opacity: !__applicationMenus.expanded && d.enableTouchMenus && !callHint.visible
                Behavior on opacity { NumberAnimation { duration: LomiriAnimation.SnapDuration } }
                visible: opacity !== 0
            }
        }

        PanelMenu {
            id: __indicators
            objectName: "indicators"

            anchors {
                top: parent.top
                right: parent.right
            }
            width: root.menuWidth
            minimizedPanelHeight: root.minimizedPanelHeight
            expandedPanelHeight: root.expandedPanelHeight
            openedHeight: root.height

            overFlowWidth: width - appMenuClear
            enableHint: !callHint.active && !fullscreenMode
            showOnClick: !callHint.visible
            panelColor: panelAreaBackground.color
            blurSource: root.blurSource
            blurRect: Qt.rect(x,
                              0,
                              root.width,
                              root.height)

            // On small screens, the Indicators' handle area is the entire top
            // bar unless there is an application menu or visible window
            // controls on the left. Leave room for those so their taps reach
            // the close/minimize/maximize buttons instead of opening indicators.
            property var appMenuClear: ((d.showWindowDecorationControls && !partialWidth)
                                        ? windowControlButtons.width + units.gu(2) : 0) +
                                       ((d.enableTouchMenus && !partialWidth) ? units.gu(7) : 0)

            onShowTapped: {
                if (callHint.active) {
                    callHint.showLiveCall();
                }
            }

            rowItemDelegate: IndicatorItem {
                id: indicatorItem
                objectName: identifier+"-panelItem"

                property int ownIndex: index
                readonly property bool overflow: parent.width - (x - __indicators.rowContentX) > __indicators.overFlowWidth
                readonly property bool hidden: !expanded && (overflow || !indicatorVisible || hideSessionIndicator || hideKeyboardIndicator)
                // HACK for indicator-session
                readonly property bool hideSessionIndicator: identifier == "ayatana-indicator-session" && Math.min(Screen.width, Screen.height) <= units.gu(60)
                // HACK for indicator-keyboard
                readonly property bool hideKeyboardIndicator: identifier == "ayatana-indicator-keyboard" && !hasKeyboard

                height: parent.height
                expanded: indicators.expanded
                selected: ListView.isCurrentItem

                identifier: model.identifier
                busName: indicatorProperties.busName
                actionsObjectPath: indicatorProperties.actionsObjectPath
                menuObjectPath: indicatorProperties.menuObjectPath

                opacity: hidden ? 0.0 : 1.0
                Behavior on opacity { LomiriNumberAnimation { duration: LomiriAnimation.SnapDuration } }

                width: ((expanded || indicatorVisible) && !hideSessionIndicator && !hideKeyboardIndicator) ? implicitWidth : 0

                Behavior on width { LomiriNumberAnimation { duration: LomiriAnimation.SnapDuration } }
            }

            pageDelegate: PanelMenuPage {
                objectName: modelData.identifier + "-page"
                submenuIndex: 0

                menuModel: delegate.menuModel

                factory: IndicatorMenuItemFactory {
                    indicator: {
                        var context = modelData.identifier;
                        if (context && context.indexOf("fake-") === 0) {
                            context = context.substring("fake-".length)
                        }
                        return context;
                    }
                    rootModel: delegate.menuModel
                }

                IndicatorDelegate {
                    id: delegate
                    busName: modelData.indicatorProperties.busName
                    actionsObjectPath: modelData.indicatorProperties.actionsObjectPath
                    menuObjectPath: modelData.indicatorProperties.menuObjectPath
                }
            }

            enabled: !applicationMenus.expanded
            opacity: !callHint.visible && !applicationMenus.expanded ? 1 : 0
            clip: true
            Behavior on opacity { LomiriNumberAnimation { duration: LomiriAnimation.SnapDuration } }

            onEnabledChanged: {
                if (!enabled) hide();
            }
        }

        // TermUB: compact host controls integrated into the real top bar rather
        // than an Android overlay. They sit immediately left of the live
        // indicator row (clock/status icons) and reserve their own touch areas,
        // so the clock and notifications are never covered. Hidden while a
        // panel/application menu or call hint owns the expanded panel.
        Item {
            id: termubTopBarControls
            objectName: "termubTopBarControls"
            anchors {
                top: parent.top
                right: parent.right
                rightMargin: Math.min(root.width - units.gu(0.5),
                                      Math.max(units.gu(0.5), __indicators.rowWidth + units.gu(0.5)))
            }
            height: root.minimizedPanelHeight
            width: termubHelperButton.width + termubFullscreenButton.width
            visible: opacity > 0
            opacity: (root.fullyClosed && !callHint.visible && !root.greeterShown) ? 1 : 0
            Behavior on opacity { LomiriNumberAnimation { duration: LomiriAnimation.SnapDuration } }

            Item {
                id: termubHelperButton
                objectName: "termubTopBarHelperNavbar"
                anchors.right: termubFullscreenButton.left
                width: units.gu(2.75)
                height: parent.height
                Accessible.name: root.termubHelperNavbar ? "Hide helper navbar" : "Show helper navbar"
                Accessible.role: Accessible.Button

                Rectangle {
                    anchors.centerIn: parent
                    width: units.gu(2.25)
                    height: width
                    radius: units.gu(0.35)
                    color: root.lightMode ? "#000000" : "#FFFFFF"
                    opacity: termubHelperMouse.pressed ? 0.16 : 0
                    Behavior on opacity { NumberAnimation { duration: 80 } }
                }

                Canvas {
                    id: termubHelperGlyph
                    anchors.centerIn: parent
                    width: root.termubIconSize
                    height: width
                    opacity: root.termubHelperNavbar ? 1.0 : 0.62
                    property color strokeColor: root.termubPanelIconColor
                    property bool helperVisible: root.termubHelperNavbar
                    onStrokeColorChanged: requestPaint()
                    onHelperVisibleChanged: requestPaint()
                    onWidthChanged: requestPaint()
                    onHeightChanged: requestPaint()

                    onPaint: {
                        var ctx = getContext("2d");
                        ctx.clearRect(0, 0, width, height);
                        ctx.strokeStyle = strokeColor;
                        ctx.fillStyle = strokeColor;
                        ctx.lineWidth = Math.max(1, width * 0.085);
                        ctx.lineJoin = "round";
                        var x = width * 0.14;
                        var y = width * 0.20;
                        var w = width * 0.72;
                        var h = width * 0.60;
                        var r = width * 0.09;
                        ctx.beginPath();
                        ctx.moveTo(x + r, y);
                        ctx.lineTo(x + w - r, y);
                        ctx.quadraticCurveTo(x + w, y, x + w, y + r);
                        ctx.lineTo(x + w, y + h - r);
                        ctx.quadraticCurveTo(x + w, y + h, x + w - r, y + h);
                        ctx.lineTo(x + r, y + h);
                        ctx.quadraticCurveTo(x, y + h, x, y + h - r);
                        ctx.lineTo(x, y + r);
                        ctx.quadraticCurveTo(x, y, x + r, y);
                        ctx.closePath();
                        ctx.stroke();
                        if (helperVisible) {
                            var inset = ctx.lineWidth * 0.5;
                            ctx.fillRect(x + inset, y + inset, w - inset * 2, h * 0.30);
                        }
                    }
                }

                MouseArea {
                    id: termubHelperMouse
                    anchors.fill: parent
                    hoverEnabled: false
                    preventStealing: true
                    onClicked: root.termubToggleHelperNavbar()
                }
            }

            Item {
                id: termubFullscreenButton
                objectName: "termubTopBarFullscreen"
                anchors.right: parent.right
                width: units.gu(2.75)
                height: parent.height
                Accessible.name: root.termubFullscreen ? "Exit fullscreen" : "Enter fullscreen"
                Accessible.role: Accessible.Button

                Rectangle {
                    anchors.centerIn: parent
                    width: units.gu(2.25)
                    height: width
                    radius: units.gu(0.35)
                    color: root.lightMode ? "#000000" : "#FFFFFF"
                    opacity: termubFullscreenMouse.pressed ? 0.16 : 0
                    Behavior on opacity { NumberAnimation { duration: 80 } }
                }

                Canvas {
                    id: termubFullscreenGlyph
                    anchors.centerIn: parent
                    width: root.termubIconSize
                    height: width
                    property color strokeColor: root.termubPanelIconColor
                    property bool fullscreenOn: root.termubFullscreen
                    onStrokeColorChanged: requestPaint()
                    onFullscreenOnChanged: requestPaint()
                    onWidthChanged: requestPaint()
                    onHeightChanged: requestPaint()

                    onPaint: {
                        var ctx = getContext("2d");
                        ctx.clearRect(0, 0, width, height);
                        ctx.strokeStyle = strokeColor;
                        ctx.lineWidth = Math.max(1, width * 0.085);
                        ctx.lineCap = "round";
                        ctx.lineJoin = "round";
                        var m = width * 0.16;
                        var a = width * 0.28;
                        var r = width - m;
                        ctx.beginPath();
                        if (!fullscreenOn) {
                            // Enter fullscreen: outer corner brackets opening inward.
                            ctx.moveTo(m + a, m); ctx.lineTo(m, m); ctx.lineTo(m, m + a);
                            ctx.moveTo(r - a, m); ctx.lineTo(r, m); ctx.lineTo(r, m + a);
                            ctx.moveTo(r, r - a); ctx.lineTo(r, r); ctx.lineTo(r - a, r);
                            ctx.moveTo(m + a, r); ctx.lineTo(m, r); ctx.lineTo(m, r - a);
                        } else {
                            // Exit fullscreen: inner brackets opening outward.
                            var c = width * 0.34;
                            var b = width * 0.19;
                            var e = width - c;
                            ctx.moveTo(c - b, c); ctx.lineTo(c, c); ctx.lineTo(c, c - b);
                            ctx.moveTo(e + b, c); ctx.lineTo(e, c); ctx.lineTo(e, c - b);
                            ctx.moveTo(e + b, e); ctx.lineTo(e, e); ctx.lineTo(e, e + b);
                            ctx.moveTo(c - b, e); ctx.lineTo(c, e); ctx.lineTo(c, e + b);
                        }
                        ctx.stroke();
                    }
                }

                MouseArea {
                    id: termubFullscreenMouse
                    anchors.fill: parent
                    hoverEnabled: false
                    preventStealing: true
                    onClicked: root.termubToggleFullscreen()
                }
            }
        }
    }

    IndicatorsLight {
        id: indicatorLights
        supportsMultiColorLed: root.supportsMultiColorLed
    }

    states: [
        State {
            name: "onscreen" //fully opaque and visible at top edge of screen
            when: !fullscreenMode || temporarilyShown
            PropertyChanges {
                target: panelArea;
                anchors.topMargin: 0
                opacity: 1;
            }
        },
        State {
            name: "offscreen" //pushed off screen
            when: fullscreenMode
            PropertyChanges {
                target: panelArea;
                anchors.topMargin: {
                    if (indicators.state !== "initial") return 0;
                    if (applicationMenus.state !== "initial") return 0;
                    return -minimizedPanelHeight;
                }
                opacity: indicators.fullyClosed && applicationMenus.fullyClosed ? 0.0 : 1.0
            }
            PropertyChanges {
                target: indicators.showDragHandle;
                anchors.bottomMargin: -units.gu(1)
            }
            PropertyChanges {
                target: applicationMenus.showDragHandle;
                anchors.bottomMargin: -units.gu(1)
            }
        }
    ]

    transitions: [
        Transition {
            to: "onscreen"
            LomiriNumberAnimation { target: panelArea; properties: "anchors.topMargin,opacity" }
        },
        Transition {
            to: "offscreen"
            LomiriNumberAnimation { target: panelArea; properties: "anchors.topMargin,opacity" }
        }
    ]
}
