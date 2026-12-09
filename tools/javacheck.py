#!/usr/bin/env python3
"""Rough Java brace/paren balance check that skips strings, chars, and comments."""
import sys

def check(path):
    s = open(path, encoding='utf-8').read()
    i = 0
    n = len(s)
    stack = []
    line = 1
    while i < n:
        c = s[i]
        if c == '\n':
            line += 1
            i += 1
        elif c == '/' and i + 1 < n and s[i+1] == '/':
            while i < n and s[i] != '\n':
                i += 1
        elif c == '/' and i + 1 < n and s[i+1] == '*':
            i += 2
            while i + 1 < n and not (s[i] == '*' and s[i+1] == '/'):
                if s[i] == '\n':
                    line += 1
                i += 1
            i += 2
        elif c == '"':
            i += 1
            while i < n:
                if s[i] == '\\':
                    i += 2
                    continue
                if s[i] == '"':
                    i += 1
                    break
                if s[i] == '\n':
                    line += 1
                i += 1
        elif c == "'":
            i += 1
            while i < n:
                if s[i] == '\\':
                    i += 2
                    continue
                if s[i] == "'":
                    i += 1
                    break
                i += 1
        elif c in '{([':
            stack.append((c, line))
            i += 1
        elif c in '})]':
            pair = {'}': '{', ')': '(', ']': '['}[c]
            if not stack or stack[-1][0] != pair:
                print('%s: unmatched %r at line %d (top=%r)' % (path, c, line, stack[-1] if stack else None))
                return False
            stack.pop()
            i += 1
        else:
            i += 1
    if stack:
        print('%s: unclosed %r from line %d' % (path, stack[-1][0], stack[-1][1]))
        return False
    print('%s: balanced' % path)
    return True

ok = True
for p in sys.argv[1:]:
    ok = check(p) and ok
sys.exit(0 if ok else 1)
