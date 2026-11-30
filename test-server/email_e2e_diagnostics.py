"""Extract only allowlisted diagnostics from potentially sensitive instrumentation output."""
import json
import re


def checkpoint_markers(output):
    markers = []
    allowed_dom = {'readyState', 'origin', 'path', 'count', 'visibleCount', 'tag', 'type', 'visible', 'disabled', 'value', 'callback'}
    allowed_top = {'previousPid', 'currentPid', 'authenticated', 'nativeEmailMatchesCanonical', 'serverSessionStatus',
                   'serverOwnerMatches', 'serverProfileStatus', 'serverEmailMatchesCanonical', 'accessTokenValidLocally'}
    for match in re.finditer(r'EMAIL_E2E_DIAGNOSTIC (\{[^\r\n]*\})', output):
        try:
            raw = json.loads(match.group(1))
        except (ValueError, TypeError):
            continue
        safe = {key: raw[key] for key in allowed_top if key in raw and isinstance(raw[key], (int, bool))}
        if raw.get('phase') in ('entry', 'native', 'rendered', 'complete'):
            safe['phase'] = raw['phase']
        if isinstance(raw.get('apiOrigin'), str) and re.fullmatch(r'http://127\.0\.0\.1:\d{1,5}', raw['apiOrigin']):
            safe['apiOrigin'] = raw['apiOrigin']
        def sanitize_dom(dom):
            allowed_strings = {'loading', 'interactive', 'complete', 'other', 'missing', 'INPUT', 'text', 'email',
                               'canonical', 'old', 'empty', 'parsed', 'unparseable', '/mobile_app', '/account/verify-email'}
            return {key: value for key, value in dom.items() if key in allowed_dom and
                    (isinstance(value, (int, bool)) or isinstance(value, str) and
                     (value in allowed_strings or key == 'origin' and re.fullmatch(r'http://127\.0\.0\.1:\d{1,5}', value)))}
        dom = raw.get('dom')
        if isinstance(dom, dict):
            safe['dom'] = sanitize_dom(dom)
        history = raw.get('history')
        if isinstance(history, list):
            safe['history'] = [sanitize_dom(item) for item in history[:8] if isinstance(item, dict)]
        markers.append(safe)
    return markers


def instrumentation_result(output):
    """Keep the instrumentation outcome codes; shortMsg is kept only when it is a plain label such as 'Process crashed.'."""
    result = {}
    short = re.findall(r'^INSTRUMENTATION_RESULT: shortMsg=(.*?)\r?$', output, re.MULTILINE)
    if short:
        result['shortMsg'] = short[-1] if re.fullmatch(r'[\w .$]{1,80}', short[-1]) else '<withheld>'
    code = re.findall(r'^INSTRUMENTATION_CODE: (-?\d+)\r?$', output, re.MULTILINE)
    if code:
        result['code'] = int(code[-1])
    if re.search(r'^INSTRUMENTATION_FAILED:', output, re.MULTILINE):
        result['failed'] = True
    return result


def crash_summary(logcat, limit=60):
    """Reduce `logcat -b crash -v threadtime` to process, exception class, signal and stack frame lines; messages are dropped."""
    summary = []
    for line in logcat.splitlines():
        match = re.match(r'^\S+ \S+\s+\d+\s+\d+ [VDIWEF] [^:]*?\s*: (.*)$', line)
        message = (match.group(1) if match else line).rstrip()
        kept = None
        if m := re.fullmatch(r'FATAL EXCEPTION: ([\w .$:-]{1,80})', message):
            kept = 'FATAL EXCEPTION: ' + m.group(1)
        elif m := re.fullmatch(r'Process: ([\w.:]+), PID: (\d+)', message):
            kept = f'Process: {m.group(1)}, PID: {m.group(2)}'
        elif m := re.match(r'(Caused by: )?([a-zA-Z_][\w$]*(?:\.[\w$]+)+(?:Exception|Error|Throwable))\b', message):
            kept = (m.group(1) or '') + m.group(2)
        elif m := re.fullmatch(r'\s*(at [\w.$<>-]+\([\w.$ :-]*\))', message):
            kept = '    ' + m.group(1)
        elif m := re.match(r'(Fatal signal \d+ \(SIG[A-Z]+\))', message):
            kept = m.group(1)
        if kept is not None:
            summary.append(kept)
            if len(summary) >= limit:
                summary.append('... truncated')
                break
    return summary
