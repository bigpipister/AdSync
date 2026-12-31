#!/usr/bin/env python3
"""讀取「IDM 帳號同步檢測」郵件 (.msg)，把稽核紀錄依帳號 (員編) 整理成時間軸。

  python audit_by_account.py 信件.msg                    列出全部帳號的時間軸
  python audit_by_account.py 信件.msg -u NE51584 NE50256  只看指定帳號
  python audit_by_account.py *.msg --summary              只列帳號一覽 (各帳號的動作次數與注意事項)
  python audit_by_account.py 信件.msg --html 報表.html     另存 HTML 報表

可一次讀多封信 (例如連續幾天的檢測信)，相同的紀錄只列一次。
只用 Python 標準函式庫 (3.8+)；.msg 也可換成另存的純文字 (.txt)。
密碼相關欄位不輸出：加密密碼、unicodePwd 一律略過，hash 只顯示前 12 碼供比對。
"""
import argparse
import glob
import html
import re
import struct
import sys
from collections import Counter, defaultdict
from datetime import datetime, timedelta

# ---------------------------------------------------------------------------
# .msg (OLE Compound File) 讀取：只取郵件本文、主旨、標頭
# ---------------------------------------------------------------------------

FREESECT, ENDOFCHAIN = 0xFFFFFFFF, 0xFFFFFFFE


class CompoundFile:

    def __init__(self, data):
        if data[:8] != b'\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1':
            raise ValueError('不是 .msg (OLE) 檔')
        self.data = data
        self.ss = 1 << struct.unpack_from('<H', data, 0x1E)[0]
        self.mss = 1 << struct.unpack_from('<H', data, 0x20)[0]
        dir_start = struct.unpack_from('<I', data, 0x30)[0]
        self.cutoff = struct.unpack_from('<I', data, 0x38)[0]
        minifat_start = struct.unpack_from('<I', data, 0x3C)[0]
        difat_start, difat_count = struct.unpack_from('<II', data, 0x44)

        difat = [s for s in struct.unpack_from('<109I', data, 0x4C) if s not in (FREESECT, ENDOFCHAIN)]
        per = self.ss // 4 - 1
        s = difat_start
        for _ in range(difat_count):
            if s in (FREESECT, ENDOFCHAIN):
                break
            vals = struct.unpack_from('<%dI' % (per + 1), self._sector(s))
            difat += [v for v in vals[:per] if v not in (FREESECT, ENDOFCHAIN)]
            s = vals[per]
        self.fat = []
        for s in difat:
            self.fat += struct.unpack_from('<%dI' % (self.ss // 4), self._sector(s))

        d = self._chain(dir_start)
        self.entries = []
        for i in range(len(d) // 128):
            e = d[i * 128:(i + 1) * 128]
            nlen = struct.unpack_from('<H', e, 0x40)[0]
            self.entries.append({
                'name': e[:max(nlen - 2, 0)].decode('utf-16-le', 'replace'),
                'type': e[0x42],
                'left': struct.unpack_from('<I', e, 0x44)[0],
                'right': struct.unpack_from('<I', e, 0x48)[0],
                'child': struct.unpack_from('<I', e, 0x4C)[0],
                'start': struct.unpack_from('<I', e, 0x74)[0],
                'size': struct.unpack_from('<I', e, 0x78)[0],
            })
        root = self.entries[0]
        self.ministream = self._chain(root['start'])[:root['size']] if root['start'] != ENDOFCHAIN else b''
        self.minifat = []
        if minifat_start != ENDOFCHAIN:
            mf = self._chain(minifat_start)
            self.minifat = list(struct.unpack_from('<%dI' % (len(mf) // 4), mf))

    def _sector(self, n):
        off = (n + 1) * self.ss
        return self.data[off:off + self.ss]

    def _chain(self, start):
        out, s, seen = [], start, set()
        while s not in (FREESECT, ENDOFCHAIN) and s < len(self.fat) and s not in seen:
            seen.add(s)
            out.append(self._sector(s))
            s = self.fat[s]
        return b''.join(out)

    def _minichain(self, start):
        out, s, seen = [], start, set()
        while s not in (FREESECT, ENDOFCHAIN) and s < len(self.minifat) and s not in seen:
            seen.add(s)
            out.append(self.ministream[s * self.mss:(s + 1) * self.mss])
            s = self.minifat[s]
        return b''.join(out)

    def root_streams(self):
        """最上層 (郵件本身，不含附件、收件人) 的 stream：名稱 → 內容"""
        out, stack = {}, [self.entries[0]['child']]
        while stack:
            i = stack.pop()
            if i in (FREESECT, ENDOFCHAIN) or i >= len(self.entries):
                continue
            e = self.entries[i]
            stack += [e['left'], e['right']]
            if e['type'] == 2:  # stream
                raw = (self._minichain(e['start']) if e['size'] < self.cutoff else self._chain(e['start']))
                out[e['name']] = raw[:e['size']]
        return out


def read_msg(path):
    """回傳 (主旨, 寄件時間字串, 郵件本文)"""
    data = open(path, 'rb').read()
    if data[:8] != b'\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1':  # 純文字檔
        for enc in ('utf-8-sig', 'cp950', 'utf-16'):
            try:
                return '', '', data.decode(enc)
            except UnicodeDecodeError:
                pass
        raise ValueError('無法辨識的檔案編碼')
    st = CompoundFile(data).root_streams()

    def prop(tag):
        if '__substg1.0_%s001F' % tag in st:
            return st['__substg1.0_%s001F' % tag].decode('utf-16-le', 'replace').rstrip('\x00')
        if '__substg1.0_%s001E' % tag in st:
            return st['__substg1.0_%s001E' % tag].decode('cp950', 'replace').rstrip('\x00')
        return ''

    body = prop('1000')
    if not body:
        raise ValueError('信件沒有純文字本文 (PR_BODY)')
    m = re.search(r'^Date:\s*(.+)$', prop('007D'), re.M)
    return prop('0037'), (m.group(1).strip() if m else ''), body


# ---------------------------------------------------------------------------
# 稽核紀錄解析
# ---------------------------------------------------------------------------

REC = re.compile(r'^(內網|外網)\t\s*(.+?)\t\s*(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\t\s*(.*?)(?=^(?:內網|外網)\t|\Z)',
                 re.S | re.M)
TS = '%Y-%m-%d %H:%M:%S'
# 新版檢測信在時間與內容之間多一欄「同步目標」：206 的鏡像名稱 (小寫英數字與 -)，沒有時為 -
TARGET = re.compile(r'\s*(-|[a-z0-9][a-z0-9-]{0,31})[ ]*\t[ ]*')


def parse_audit(body):
    i = body.find('稽核紀錄')
    if i < 0:
        return []
    body = body[i:]
    first = REC.search(body)
    # 以表頭判斷這封信有沒有「同步目標」欄 (舊版檢測信沒有，改用網域名稱判斷鏡像)
    has_target = '同步目標' in body[:first.start() if first else len(body)]
    recs = []
    for m in REC.finditer(body):
        detail, target = m.group(4), None
        if has_target:
            t = TARGET.match(detail)
            if t:
                target = '' if t.group(1) == '-' else t.group(1)
                detail = detail[t.end():]
        detail = detail.replace('\r\n', '\n').strip().rstrip('\t').strip()
        recs.append({'zone': m.group(1), 'act': m.group(2).strip(), 'time': m.group(3), 'detail': detail,
                     'target': target})
    return recs


def first_dn(detail):
    m = re.search(r'^dn:\s*(.+)$', detail, re.M)
    return m.group(1).strip() if m else ''


def rdn_value(dn):
    m = re.match(r'\s*\w+=([^,]+)', dn)
    return m.group(1) if m else ''


def domain_of(dn):
    m = re.search(r'(DC=.*)$', dn, re.I)
    return m.group(1) if m else ''


def parent_of(dn):
    return dn.split(',', 1)[1] if ',' in dn else ''


def short_hash(h):
    return h[:12] if h else ''


def ts_of(s):
    try:
        return datetime.strptime(s[:19], TS)
    except ValueError:
        return None


def is_mirror(dom, target):
    """是否為鏡像 AD (206) 的紀錄：有同步目標欄時以該欄為準，舊版檢測信才用網域名稱判斷"""
    if target is not None:
        return bool(target)
    d = dom.lower()
    return 'mirror' in d or 'adfs' in d


# 各網域的稱呼：外網主網域不另標，鏡像標「鏡像」(有名稱時一併顯示)，其餘依 DN 判斷
def domain_label(dom, main_domains, target=None):
    d = dom.lower()
    if is_mirror(dom, target):
        return '鏡像 %s' % target if target else '鏡像'
    if d.startswith('dc=fia,'):
        return '匯整'
    if d in main_domains:
        return ''
    return dom


def build(recs):
    """回傳 {帳號: [事件]}；事件 = dict(time, zone, act, where, text, flag)"""
    events = defaultdict(list)
    seen = set()
    created = {}          # (帳號, 網域, 同步目標) → 建立時間
    inner_hash = {}       # 帳號 → 最近一次內網攔截到的 hash
    pwd_change_at = set() # (帳號, 時間) 203/206/205 寫密碼的時間
    main_domains = set()

    recs = sorted(recs, key=lambda r: r['time'])
    for r in recs:
        if r['act'] == 'Create user':
            dn = first_dn(r['detail'])
            created[(rdn_value(dn).upper(), domain_of(dn).lower(), r.get('target') or '')] = r['time']
        if r['act'] in ('Create user', 'Update user attribute', 'User password changes') and r['zone'] == '外網':
            dom = domain_of(first_dn(r['detail'])).lower()
            if dom and not is_mirror(dom, r.get('target')) and not dom.startswith('dc=fia,'):
                main_domains.add(dom)
        if r['act'] == 'User password changes':
            pwd_change_at.add((rdn_value(first_dn(r['detail'])).upper(), r['time']))

    def add(acct, r, text, where='', flag=''):
        key = (acct, r['time'], r['zone'], r['act'], where, text)
        if key in seen:
            return
        seen.add(key)
        events[acct].append({'time': r['time'], 'zone': r['zone'], 'act': r['act'], 'where': where,
                             'text': text, 'flag': flag})

    for r in recs:
        act, det = r['act'], r['detail']
        dn = first_dn(det)
        where = domain_label(domain_of(dn), main_domains, r.get('target')) if dn else ''

        if act == 'User password filter':
            m = re.search(r'change cn:\s*(\w+), hash password:\s*(\w+)', det)
            if m:
                acct, h = m.group(1).upper(), m.group(2)
                if r.get('target'):
                    # 鏡像 AD 上的攔截 (密碼落地)：程式 (206) 寫入的回寫，或使用者直接在鏡像 AD 改密碼
                    t = ts_of(r['time'])
                    by_sync = any((acct, (t + timedelta(seconds=d)).strftime(TS)) in pwd_change_at
                                  for d in range(-5, 6)) if t else False
                    label = '鏡像 %s' % r['target']
                    if by_sync:
                        add(acct, r, '鏡像攔截：程式寫入的密碼回寫 (hash %s)' % short_hash(h), label)
                    else:
                        add(acct, r, '鏡像攔截：使用者在鏡像 AD 改密碼，待回寫主 AD (hash %s)' % short_hash(h), label)
                elif r['zone'] == '內網':
                    inner_hash[acct] = h
                    add(acct, r, '內網攔截到新密碼 (hash %s)' % short_hash(h))
                else:
                    t = ts_of(r['time'])
                    by_sync = any((acct, (t + timedelta(seconds=d)).strftime(TS)) in pwd_change_at
                                  for d in range(-5, 6)) if t else False
                    if by_sync:
                        add(acct, r, '外網攔截：程式寫入的密碼回寫 (hash %s)' % short_hash(h))
                    elif inner_hash.get(acct) == h:
                        add(acct, r, '外網攔截：外網直接改密碼，與內網相同 (hash %s)' % short_hash(h))
                    else:
                        add(acct, r, '外網攔截：外網直接改密碼 (hash %s)' % short_hash(h), flag='外網自改')
                continue
            m = re.search(r'trigger by\s*(\w+)', det)
            if m:
                add(m.group(1).upper(), r, '%s攔截到密碼，但資料庫還沒有此帳號 (稍後重試)' % r['zone'])
                continue
            add('(其他)', r, det[:200])
            continue

        if act in ('Add member to group', 'Remove member from group', 'Add member', 'Remove member'):
            grp = rdn_value(dn)
            for m in re.finditer(r'^member:\s*(.+)$', det, re.M):
                acct = rdn_value(m.group(1)).upper()
                verb = '加入' if act.startswith('Add') else '移出'
                add(acct, r, '%s群組 %s' % (verb, grp), where)
            continue

        if act == 'Delete user child object':
            # 刪除帳號前先刪掉帳號底下的子物件：歸到所屬帳號 (第一個 OU 之前、最靠近 OU 的那段 CN)
            m = re.search(r'(?:^|,)\s*CN=([^,]+),\s*OU=', dn, re.I)
            owner = m.group(1).upper() if m else '(其他)'
            add(owner, r, '刪除帳號底下的子物件 %s' % dn.split(',', 1)[0].strip(), where)
            continue

        acct = rdn_value(dn).upper() if dn else ''
        if not acct:
            add('(其他)', r, det[:200])
            continue
        if act == 'Create user':
            add(acct, r, '建立帳號於 %s' % parent_of(dn), where)
        elif act == 'Update user attribute':
            attrs = re.findall(r'^(?:replace|add|delete):\s*(\S+)', det, re.M)
            if re.search(r'^userParameters:\s*DELETE\s*$', det, re.M):
                add(acct, r, '停用標記 (刪除流程第一步：userAccountControl / userParameters=DELETE)', where,
                    flag='刪除標記')
            else:
                add(acct, r, '修改屬性：%s' % ', '.join(dict.fromkeys(attrs)), where)
        elif act == 'Move user':
            add(acct, r, '搬移到 %s' % parent_of(dn), where)
        elif act == 'Delete user':
            add(acct, r, '刪除帳號', where)
        elif act == 'Unlock user':
            add(acct, r, '解鎖', where)
        elif act == 'Mark user':
            add(acct, r, '標記 (204)', where)
        elif act == 'User password changes':
            src = re.search(r'LDAP pwdlastset:\s*([\d\- :.]+)', det)
            ad = re.search(r'AD pwdlastset:\s*([\d\- :.]+)', det)
            h = re.search(r'userPassword\s*:\s*(\w+)', det)
            src_t, ad_t = (ts_of(src.group(1)) if src else None), (ts_of(ad.group(1)) if ad else None)
            c = created.get((acct, domain_of(dn).lower(), r.get('target') or ''))
            c_t = ts_of(c) if c else None
            if c_t and ad_t and abs((ad_t - c_t).total_seconds()) <= 2:
                kind, flag = '新增帳號後再設一次同樣的密碼 (重複)', '新增後重設'
            elif src_t and ad_t and src_t > ad_t:
                kind, flag = '同步密碼 (來源較新)', ''
            else:
                kind, flag = '來源密碼較舊，覆蓋目標 AD 上較新的密碼 (外網自改被改回)', '被改回'
            text = '%s；來源 %s、目標原本 %s；hash %s' % (
                kind, src.group(1).strip()[:19] if src else '?', ad.group(1).strip()[:19] if ad else '?',
                short_hash(h.group(1) if h else ''))
            add(acct, r, text, where, flag)
        else:
            add(acct, r, det.splitlines()[0][:150] if det else '', where)

    for v in events.values():
        v.sort(key=lambda e: e['time'])
    return events


def account_summary(evts):
    c = Counter()
    for e in evts:
        t = e['text']
        if t.startswith('建立帳號'):
            c['建立'] += 1
        elif t.startswith('修改屬性'):
            c['修改'] += 1
        elif t.startswith('搬移'):
            c['搬移'] += 1
        elif t.startswith('刪除帳號'):
            c['刪除'] += 1
        elif e['act'] == 'User password changes':
            c['寫密碼'] += 1
    flags = list(dict.fromkeys(e['flag'] for e in evts if e['flag']))
    return c, flags


# ---------------------------------------------------------------------------
# 輸出
# ---------------------------------------------------------------------------

def fmt_event(e):
    where = ('[%s] ' % e['where']) if e['where'] else ''
    flag = ('  ◆%s' % e['flag']) if e['flag'] else ''
    return '  %s  %s  %-28s %s%s%s' % (e['time'], e['zone'], e['act'], where, e['text'], flag)


def print_text(sources, events, accounts, summary_only):
    for s in sources:
        print('# %s  %s  稽核 %d 筆' % (s['file'], (s['subject'] + ' ' + s['date']).strip(), s['count']))
    print()
    if summary_only or not accounts:
        print('%-12s %4s  %s' % ('帳號', '事件', '動作 / 注意'))
        for a in sorted(events):
            c, flags = account_summary(events[a])
            acts = ' '.join('%s%d' % (k, v) for k, v in c.items())
            print('%-12s %4d  %s%s' % (a, len(events[a]), acts, ('  ◆' + '、'.join(flags)) if flags else ''))
        if summary_only:
            return
        print()
    for a in (accounts or sorted(events)):
        evts = events.get(a)
        if not evts:
            print('== %s：稽核紀錄中沒有此帳號' % a)
            continue
        c, flags = account_summary(evts)
        print('== %s  (%d 筆%s)' % (a, len(evts), ('；注意：' + '、'.join(flags)) if flags else ''))
        for e in evts:
            print(fmt_event(e))
        print()


def write_html(path, sources, events, accounts):
    accts = accounts or sorted(events)
    h = lambda s: html.escape(str(s))
    out = ['<!doctype html><html lang="zh-Hant"><head><meta charset="utf-8"><title>稽核紀錄依帳號</title><style>',
           'body{font-family:"Microsoft JhengHei","Noto Sans TC",sans-serif;line-height:1.5;margin:24px}',
           'table{border-collapse:collapse;width:100%;margin:6px 0 20px}th,td{border:1px solid #ddd;padding:5px 8px;'
           'text-align:left;vertical-align:top}th{background:#f5f5f5}.flag{color:#c62828;font-weight:700}'
           '.muted{color:#666}h3{margin:18px 0 4px}</style></head><body>',
           '<h2>稽核紀錄依帳號整理</h2>']
    for s in sources:
        out.append('<div class="muted">%s　%s　稽核 %d 筆</div>' % (h(s['file']), h((s['subject'] + ' ' + s['date']).strip()), s['count']))
    out.append('<table><tr><th>帳號</th><th>事件</th><th>動作</th><th>注意</th></tr>')
    for a in accts:
        evts = events.get(a, [])
        c, flags = account_summary(evts)
        out.append('<tr><td><a href="#%s">%s</a></td><td>%d</td><td>%s</td><td class="flag">%s</td></tr>' % (
            h(a), h(a), len(evts), h(' '.join('%s %d' % kv for kv in c.items())), h('、'.join(flags))))
    out.append('</table>')
    for a in accts:
        evts = events.get(a, [])
        out.append('<h3 id="%s">%s</h3>' % (h(a), h(a)))
        if not evts:
            out.append('<p class="muted">稽核紀錄中沒有此帳號</p>')
            continue
        out.append('<table><tr><th>時間</th><th>場域</th><th>作業</th><th>網域</th><th>內容</th><th>注意</th></tr>')
        for e in evts:
            out.append('<tr><td>%s</td><td>%s</td><td>%s</td><td>%s</td><td>%s</td><td class="flag">%s</td></tr>' % (
                h(e['time']), h(e['zone']), h(e['act']), h(e['where'] or '外網'), h(e['text']), h(e['flag'])))
        out.append('</table>')
    out.append('</body></html>')
    open(path, 'w', encoding='utf-8').write('\n'.join(out))


def main():
    try:
        sys.stdout.reconfigure(encoding='utf-8')
    except Exception:
        pass
    ap = argparse.ArgumentParser(description='把 IDM 帳號同步檢測信的稽核紀錄依帳號整理')
    ap.add_argument('files', nargs='+', help='.msg 檔 (可用萬用字元，可多個)')
    ap.add_argument('-u', '--user', nargs='+', default=[], help='只列出這些帳號 (員編，如 NE51584)')
    ap.add_argument('--summary', action='store_true', help='只列帳號一覽')
    ap.add_argument('--html', help='另存 HTML 報表')
    a = ap.parse_args()

    files = [f for p in a.files for f in (glob.glob(p) or [p])]
    recs, sources = [], []
    for f in files:
        try:
            subject, date, body = read_msg(f)
        except Exception as ex:
            print('讀取失敗 %s：%s' % (f, ex), file=sys.stderr)
            continue
        r = parse_audit(body)
        sources.append({'file': f, 'subject': subject, 'date': date, 'count': len(r)})
        recs += r
    if not recs:
        print('沒有讀到稽核紀錄', file=sys.stderr)
        return 1

    events = build(recs)
    accounts = [u.upper() for u in a.user]
    print_text(sources, events, accounts, a.summary)
    if a.html:
        write_html(a.html, sources, events, accounts)
        print('HTML：%s' % a.html)
    return 0


if __name__ == '__main__':
    sys.exit(main())
