#!/usr/bin/env bash
# Style guard for the conventions in AGENTS.md. Fails on emoji/symbol "icons" in UI strings,
# accent gradients, and one-off colours that bypass UiKit tokens.
cd "$(dirname "$0")/../app/src/com/hyarto/animit/remote" || exit 1
python3 - <<'PY'
import glob, re, sys
UI = [f for f in glob.glob('*.java') if f.endswith(('Activity.java', 'Page.java', 'Controller.java', 'Adapter.java', 'Kit.java', 'Nav.java'))]
emoji = re.compile('"[^"]*(?:[\u2190-\u21ff\u2300-\u23ff\u25a0-\u25c0\u2600-\u27bf\u2b00-\u2bff\uff0b\u2039\u203a\U0001F000-\U0001FAFF])[^"]*"')
accent = re.compile(r'ACCENT2|\.gradient\(|0x[fF]{2}(?:ff6fa5|8f7bff|[fF]6[cC]177)')
bad = []
for f in sorted(UI):
    if f in ('AutoSaveManager.java', 'UiKit.java'): continue
    for i, line in enumerate(open(f, encoding='utf-8'), 1):
        code = line.strip()
        if code.startswith(('//', '*', '/*')) or 'ui-lint:ok' in line: continue
        if emoji.search(line): bad.append((f, i, 'emoji/symbol used as icon (use Icons)', code))
        if accent.search(line): bad.append((f, i, 'second accent / gradient (use UiKit.ACCENT)', code))
for f, i, why, code in bad:
    print(f'{f}:{i}: {why}\n    {code[:120]}')
print(f'ui_lint: {len(bad)} issue(s) in {len(UI)} UI files')
sys.exit(1 if bad else 0)
PY
