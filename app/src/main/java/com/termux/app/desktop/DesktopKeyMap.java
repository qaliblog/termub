package com.termux.app.desktop;

import android.view.KeyEvent;

/**
 * Android {@link KeyEvent} key codes to Linux input (evdev) key codes for the guest.
 *
 * <p>The guest bridge injects evdev scan codes into Mir's virtual keyboard; Mir adds the XKB
 * offset itself. Keeping the table here means hardware keyboards, the IME and the mini-keyboard
 * all produce the same guest key codes.
 */
final class DesktopKeyMap {

    private DesktopKeyMap() {}

    static final int MOD_CTRL = 1;
    static final int MOD_ALT = 2;
    static final int MOD_SHIFT = 4;

    /** Linux KEY_A..KEY_Z ordered by Android KEYCODE_A..KEYCODE_Z (alphabetical). */
    private static final int[] LETTER_EVDEV = {
        30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
        49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44
    };
    /** Linux KEY_0..KEY_9 ordered by Android KEYCODE_0..KEYCODE_9. */
    private static final int[] DIGIT_EVDEV = {11, 2, 3, 4, 5, 6, 7, 8, 9, 10};
    /** Linux KEY_F1..KEY_F12 ordered by Android KEYCODE_F1..KEYCODE_F12. */
    private static final int[] F_EVDEV = {59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 87, 88};

    static boolean isModifierKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_SHIFT_LEFT:
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
            case KeyEvent.KEYCODE_CTRL_LEFT:
            case KeyEvent.KEYCODE_CTRL_RIGHT:
            case KeyEvent.KEYCODE_ALT_LEFT:
            case KeyEvent.KEYCODE_ALT_RIGHT:
            case KeyEvent.KEYCODE_META_LEFT:
            case KeyEvent.KEYCODE_META_RIGHT:
                return true;
            default:
                return false;
        }
    }

    static int modifiersFromMetaState(int metaState) {
        int mods = 0;
        if ((metaState & (KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON
                | KeyEvent.META_CTRL_RIGHT_ON)) != 0) mods |= MOD_CTRL;
        if ((metaState & (KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON
                | KeyEvent.META_ALT_RIGHT_ON)) != 0) mods |= MOD_ALT;
        if ((metaState & (KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON
                | KeyEvent.META_SHIFT_RIGHT_ON)) != 0) mods |= MOD_SHIFT;
        return mods;
    }

    /** @return Linux evdev key code, or -1 when the key has no mapping. */
    static int toEvdev(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            return LETTER_EVDEV[keyCode - KeyEvent.KEYCODE_A];
        }
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return DIGIT_EVDEV[keyCode - KeyEvent.KEYCODE_0];
        }
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12) {
            return F_EVDEV[keyCode - KeyEvent.KEYCODE_F1];
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            // KEY_KP0..KEY_KP9 are not contiguous after KEY_KP3, so spell them out.
            switch (keyCode) {
                case KeyEvent.KEYCODE_NUMPAD_0: return 82;
                case KeyEvent.KEYCODE_NUMPAD_1: return 79;
                case KeyEvent.KEYCODE_NUMPAD_2: return 80;
                case KeyEvent.KEYCODE_NUMPAD_3: return 81;
                case KeyEvent.KEYCODE_NUMPAD_4: return 75;
                case KeyEvent.KEYCODE_NUMPAD_5: return 76;
                case KeyEvent.KEYCODE_NUMPAD_6: return 77;
                case KeyEvent.KEYCODE_NUMPAD_7: return 71;
                case KeyEvent.KEYCODE_NUMPAD_8: return 72;
                case KeyEvent.KEYCODE_NUMPAD_9: return 73;
                default: return -1;
            }
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_SPACE: return 57;
            case KeyEvent.KEYCODE_ENTER: return 28;
            case KeyEvent.KEYCODE_DEL: return 14;
            case KeyEvent.KEYCODE_TAB: return 15;
            case KeyEvent.KEYCODE_ESCAPE: return 1;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 111;
            case KeyEvent.KEYCODE_MOVE_HOME: return 102;
            case KeyEvent.KEYCODE_MOVE_END: return 107;
            case KeyEvent.KEYCODE_PAGE_UP: return 104;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 109;
            case KeyEvent.KEYCODE_DPAD_UP: return 103;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 108;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 105;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 106;
            case KeyEvent.KEYCODE_INSERT: return 110;
            case KeyEvent.KEYCODE_SYSRQ: return 99;
            case KeyEvent.KEYCODE_BREAK: return 119;
            case KeyEvent.KEYCODE_MENU: return 127;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 58;
            case KeyEvent.KEYCODE_GRAVE: return 41;
            case KeyEvent.KEYCODE_MINUS: return 12;
            case KeyEvent.KEYCODE_EQUALS: return 13;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 26;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 27;
            case KeyEvent.KEYCODE_BACKSLASH: return 43;
            case KeyEvent.KEYCODE_SEMICOLON: return 39;
            case KeyEvent.KEYCODE_APOSTROPHE: return 40;
            case KeyEvent.KEYCODE_SLASH: return 53;
            case KeyEvent.KEYCODE_COMMA: return 51;
            case KeyEvent.KEYCODE_PERIOD: return 52;
            case KeyEvent.KEYCODE_AT: return 3;       // KEY_2, shifted
            case KeyEvent.KEYCODE_POUND: return 4;    // KEY_3, shifted
            case KeyEvent.KEYCODE_PLUS: return 13;    // KEY_EQUAL, shifted
            case KeyEvent.KEYCODE_STAR: return 8;     // KEY_7, shifted
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE: return 98;
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY: return 55;
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT: return 74;
            case KeyEvent.KEYCODE_NUMPAD_ADD: return 78;
            case KeyEvent.KEYCODE_NUMPAD_DOT: return 83;
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 96;
            default:
                return -1;
        }
    }

    /**
     * Android key code for a printable BMP character typed through the IME or mini-keyboard,
     * or -1 when the character has no key equivalent on a US layout.
     */
    static int keyCodeForChar(int codePoint) {
        if (codePoint >= 'a' && codePoint <= 'z') {
            return KeyEvent.KEYCODE_A + (codePoint - 'a');
        }
        if (codePoint >= 'A' && codePoint <= 'Z') {
            return KeyEvent.KEYCODE_A + (codePoint - 'A');
        }
        if (codePoint >= '0' && codePoint <= '9') {
            return KeyEvent.KEYCODE_0 + (codePoint - '0');
        }
        switch (codePoint) {
            case ' ': return KeyEvent.KEYCODE_SPACE;
            case '\n': return KeyEvent.KEYCODE_ENTER;
            case '\t': return KeyEvent.KEYCODE_TAB;
            case '\b': return KeyEvent.KEYCODE_DEL;
            case '-': return KeyEvent.KEYCODE_MINUS;
            case '=': return KeyEvent.KEYCODE_EQUALS;
            case '[': return KeyEvent.KEYCODE_LEFT_BRACKET;
            case ']': return KeyEvent.KEYCODE_RIGHT_BRACKET;
            case '\\': return KeyEvent.KEYCODE_BACKSLASH;
            case ';': return KeyEvent.KEYCODE_SEMICOLON;
            case '\'': return KeyEvent.KEYCODE_APOSTROPHE;
            case '/': return KeyEvent.KEYCODE_SLASH;
            case '`': return KeyEvent.KEYCODE_GRAVE;
            case ',': return KeyEvent.KEYCODE_COMMA;
            case '.': return KeyEvent.KEYCODE_PERIOD;
            case '@': return KeyEvent.KEYCODE_AT;
            case '+': return KeyEvent.KEYCODE_PLUS;
            case '*': return KeyEvent.KEYCODE_STAR;
            case '#': return KeyEvent.KEYCODE_POUND;
            default: return -1;
        }
    }

    /** Whether a character mapped by {@link #keyCodeForChar(int)} requires Shift on a US layout. */
    static boolean charNeedsShift(int codePoint) {
        return (codePoint >= 'A' && codePoint <= 'Z')
            || codePoint == '@' || codePoint == '+' || codePoint == '*' || codePoint == '#';
    }

    /** Extra shift needed for Android key codes that name a shifted symbol directly. */
    static boolean needsShift(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_AT:
            case KeyEvent.KEYCODE_POUND:
            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_STAR:
                return true;
            default:
                return false;
        }
    }
}
