"""A tiny blurred phone glimpse that never carries a payment or password screen out of Hermes."""
import io

GLIMPSE_WIDTH, GLIMPSE_HEIGHT = 160, 356
GLIMPSE_BYTES = 32_000


def encode(image):
    """Downsample, blur and JPEG-encode in memory; no raw frame is returned or written."""
    from PIL import Image, ImageFilter

    shown = image.convert('RGB')
    shown.thumbnail((GLIMPSE_WIDTH, GLIMPSE_HEIGHT), Image.Resampling.LANCZOS)
    shown = shown.filter(ImageFilter.GaussianBlur(6))
    out = io.BytesIO()
    for quality in (58, 48, 38):
        out.seek(0)
        out.truncate()
        shown.save(out, format='JPEG', quality=quality, optimize=True)
        if out.tell() <= GLIMPSE_BYTES:
            return out.getvalue()
    return None


def preview(phone, *, profile, folder, tools, redact, keyboard_probe):
    """The safe blurred preview for this phone, or None. Refusal is quiet and happens before a frame is encoded."""
    try:
        def safe_window():
            window, package = phone.focus()
            shade, secure, _ = phone.driver_window(window)
            if secure or shade:
                return None
            masks = tools._masks_for(profile, folder)
            # Never phone.screen(): its view() may reset autofill on the live phone while the agent is in a form.
            screen = tools.Screen(phone.tree(), package=package, window=window, masks=masks, redact=redact)
            shown_keyboard = keyboard_probe(phone.adb) if keyboard_probe is not None else None
            if shown_keyboard == 'password' or any(tools.secret_field(node) for node in screen.nodes):
                return None
            if screen.checkout(ignore_keyboard_accessory=shown_keyboard is True):
                return None
            if any((node.get('resource-id') or '').endswith(tools.OVERVIEW_ID) for node in screen.nodes):
                return None
            if screen.package in getattr(masks, 'filled_packages', set()):
                return None
            return window, package

        before = safe_window()
        if before is None:
            return None
        captured = phone.screenshot()
        after = safe_window()
        if after is None or after != before:
            return None
        return encode(captured)
    except Exception:  # health: an unreadable or protected screen has no glimpse
        return None
    finally:
        phone.close()
