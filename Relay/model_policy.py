"""Single inference policy shared by the personal worker's four model paths."""

SONNET = "claude-sonnet-5-6"


def sonnet_reply(result):
    """Reject errors and unreported or mixed model responses before any cache write."""
    if not isinstance(result, dict) or result.get("is_error"):
        return False
    usage = result.get("modelUsage")
    return (isinstance(usage, dict) and set(usage) == {SONNET}
            and isinstance(usage[SONNET], dict) and bool(usage[SONNET]))
