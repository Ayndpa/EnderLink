package enderlink.overlay;

import org.lwjgl.sdl.SDLClipboard;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDLKeyboard;
import org.lwjgl.sdl.SDLKeycode;
import org.lwjgl.sdl.SDLMouse;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.sdl.SDL_KeyboardEvent;

/**
 * Minecraft 26.x (SDL3): every event goes through our wrapper around SDLEvents.SDL_PollEvent.
 * Returning true consumes the event (Minecraft never sees it). Only loaded when SDL is in use.
 */
final class SdlInput implements Overlay.Platform {
    private final Overlay o;
    private long window;
    private boolean savedRelative, stoppedText;

    SdlInput(Overlay o) {
        this.o = o;
    }

    void setWindow(long w) {
        if (w != 0) window = w;
    }

    boolean handle(Object ev) {
        SDL_Event e = (SDL_Event) ev;
        int type = e.type();
        switch (type) {
            case SDLEvents.SDL_EVENT_KEY_DOWN:
            case SDLEvents.SDL_EVENT_KEY_UP: {
                SDL_KeyboardEvent k = e.key();
                int key = k.key(), mod = k.mod() & 0xFFFF;
                int logical = key == SDLKeycode.SDLK_F3 ? Overlay.K_F3 : key == SDLKeycode.SDLK_F9 ? Overlay.K_F9
                        : key == SDLKeycode.SDLK_ESCAPE ? Overlay.K_ESC
                        : key == SDLKeycode.SDLK_BACKSPACE ? Overlay.K_BACKSPACE
                        : key == SDLKeycode.SDLK_RETURN || key == SDLKeycode.SDLK_KP_ENTER ? Overlay.K_ENTER
                        : key == SDLKeycode.SDLK_V ? Overlay.K_V : key == SDLKeycode.SDLK_C ? Overlay.K_C
                        : key == SDLKeycode.SDLK_TAB ? Overlay.K_TAB : Overlay.K_OTHER;
                boolean shift = (mod & SDLKeycode.SDL_KMOD_SHIFT) != 0;
                boolean ctrl = (mod & (SDLKeycode.SDL_KMOD_CTRL | SDLKeycode.SDL_KMOD_GUI)) != 0;
                // room codes are A-Z / 0-9: type straight from key events, so no IME gets involved
                if (o.isOpen() && k.down() && !ctrl && ((key >= 'a' && key <= 'z') || (key >= '0' && key <= '9'))) {
                    o.text(String.valueOf((char) key));
                    return true;
                }
                return o.key(this, logical, k.down(), k.repeat(), shift, ctrl);
            }
            case SDLEvents.SDL_EVENT_TEXT_INPUT:
                return o.isOpen();  // characters come from key events while the panel is open
            case SDLEvents.SDL_EVENT_TEXT_EDITING:
                return o.isOpen();
            case SDLEvents.SDL_EVENT_MOUSE_MOTION: {
                float d = density();
                return o.mouseMove(this, e.motion().x() * d, e.motion().y() * d);
            }
            case SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN:
            case SDLEvents.SDL_EVENT_MOUSE_BUTTON_UP: {
                if (!o.isOpen()) return false;
                float d = density();
                o.mouseMove(this, e.button().x() * d, e.button().y() * d);
                if (type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_UP) return false;  // releases always reach the game
                if (e.button().button() == 1) o.click(this);
                return true;
            }
            case SDLEvents.SDL_EVENT_MOUSE_WHEEL:
                if (!o.isOpen()) return false;
                o.scroll(e.wheel().y());
                return true;
            default:
                return false;
        }
    }

    /** SDL mouse coordinates are in window points; the overlay works in framebuffer pixels. */
    private float density() {
        if (window == 0) return 1f;
        float d = SDLVideo.SDL_GetWindowPixelDensity(window);
        return d > 0 ? d : 1f;
    }

    @Override
    public void cursorFree(boolean free) {
        if (window == 0) return;
        if (free) {
            savedRelative = SDLMouse.SDL_GetWindowRelativeMouseMode(window);
            if (savedRelative) SDLMouse.SDL_SetWindowRelativeMouseMode(window, false);
        } else {
            textInput(false);
            if (savedRelative) SDLMouse.SDL_SetWindowRelativeMouseMode(window, true);
            savedRelative = false;
        }
    }

    @Override
    public String clipboard() {
        return SDLClipboard.SDL_GetClipboardText();
    }

    @Override
    public void clipboard(String s) {
        SDLClipboard.SDL_SetClipboardText(s);
    }

    /** While our field has focus, SDL text input (and with it the system IME) is off; restored afterwards. */
    @Override
    public void textInput(boolean on) {
        if (window == 0) return;
        if (on && SDLKeyboard.SDL_TextInputActive(window)) {
            SDLKeyboard.SDL_StopTextInput(window);
            stoppedText = true;
        } else if (!on && stoppedText) {
            SDLKeyboard.SDL_StartTextInput(window);
            stoppedText = false;
        }
    }
}
