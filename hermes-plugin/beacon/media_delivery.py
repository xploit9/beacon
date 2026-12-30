"""One gate for telling the model how a file reaches the owner's phone: an owned Beacon chat on an app that shows file cards."""


def verify_owned(native, owner, provider, profile, session_id):
    """Recheck ownership at the point of use so an adopted or replaced row cannot ride a stale check."""
    principal = native.current_principal(owner, provider, profile, session_id)
    if principal:
        native.verify(owner, provider, profile, session_id, None, True, principal)
        return
    native.verify(owner, provider, profile, session_id)


def file_cards_ready(mobile, native, owner, provider, profile, session_id):
    """True only for the owner's own chat when the owner's newest phone reports the version that renders file cards."""
    if not (owner and provider and profile and session_id):
        return False
    try:
        if not mobile.newest_app_version(owner, provider):
            return False
        verify_owned(native, owner, provider, profile, session_id)
    except (LookupError, ValueError, RuntimeError):
        return False
    return True
