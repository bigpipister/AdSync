#!/usr/bin/env python3
"""e2e 每一輪的驗證：讀 e2e.sh 傾印的 AD (LDIF) 與 DB 狀態，比對內網 → 外網 → 鏡像 / 匯整

  check.py <本輪目錄> [前一輪目錄] [基準輪目錄]

一致性檢查（以 DN 轉換後逐物件、逐欄位比對）
  P1 內網 AD → 外網 AD   OU、群組、帳號（帳號需 extensionAttribute1=1 且已有密碼才「必須存在」）
  P2 外網 AD → 鏡像 AD   OU、群組、帳號（帳號需外網 details 已有密碼 hash 才「必須存在」）
  P3 內網 AD → 匯整 AD   帳號（扁平放在 OU=AHBDE，UPN 固定為 cn@fia.gov.tw，不比 memberOf）
  排除清單 (-2) 的帳號不比對；初始資料本來就有的差異以基準輪扣除，只看「本輪新增」的差異

情境檢查
  expects.txt   <ex|mirror|trans|in|pc> <ou|group|person> <key> <屬性|@present|@absent> [值]
  binds.txt     <ad> <帳號> <ok|fail> <預期 ok|fail>     （e2e.sh 先實際 bind 再寫入）
  keys.txt      本輪異動的物件名稱：job log 中 (Dryrun : false) 的操作不屬於這些物件 → 多餘操作
  jobs.txt      <job>\t<exit>\t<log>：exit 非 0 或出現基準輪沒有的 ERROR → 失敗
輸出 diffs.json、ops.json、errors.json、report.txt；全部通過 exit 0，否則 exit 1
"""
import base64
import json
import os
import re
import sys

# pc：內網 PC 用新 AD（E2E_PC=1 才有傾印，僅供情境預期與登入驗證使用，不做整體一致性比對）
DOM = {'in': 'dc=intbca,dc=gov,dc=tw', 'ex': 'dc=entbca,dc=gov,dc=tw',
       'mirror': 'dc=mirror,dc=gov,dc=tw', 'trans': 'dc=fia,dc=gov,dc=tw', 'pc': 'dc=pc,dc=gov,dc=tw'}
UPN = {'in': '@intbca.gov.tw', 'ex': '@entbca.gov.tw', 'mirror': '@mirror.gov.tw', 'trans': '@fia.gov.tw',
       'pc': '@pc.gov.tw'}
MOF_IN = 'ou=mof,' + DOM['in']
TRANS_MOF = 'ou=ahbde,' + DOM['trans']

PATTRS = ['dn', 'employeeid', 'sn', 'ou', 'extensionattribute1', 'extensionattribute2', 'accountexpires',
          'userprincipalname', 'samaccountname', 'title', 'department'] + \
         ['extensionattribute%d' % i for i in range(10, 16)] + \
         ['displayname', 'useraccountcontrol', 'userparameters', 'pager', 'memberof']
GATTRS = ['dn', 'samaccountname', 'displayname', 'grouptype'] + \
         ['extensionattribute%d' % i for i in range(10, 16)] + ['memberof']
OATTRS = ['displayname']
# userAccountControl 由 AD 計算的位元 (LOCKOUT、PASSWORD_EXPIRED)，同程式的比對方式
UAC_COMPUTED = 0x10 | 0x800000
NEVER = {'', '0', '9223372036854775807'}
NEAR_NEVER = 9223372036854000000


def ex_rules(attr, key, e, val):
    """外網轉換內網資料時的既定規則（ActivedirectoryScanService 轉 external_details）：
    pager 一律 0；不同步到外網 (extensionAttribute1=0) 的啟用帳號轉為 514 / SUSPEND"""
    if attr == 'pager':
        return '0'
    ext1 = (e.get('extensionattribute1') or [''])[0]
    uac = (e.get('useraccountcontrol') or ['0'])[0]
    if ext1 == '0' and (int(uac) & ~UAC_COMPUTED) == 512:
        if attr == 'useraccountcontrol':
            return '514'
        if attr == 'userparameters':
            return 'SUSPEND'
    return val


def ndn(dn):
    """DN 正規化：小寫、去掉 RDN 前後空白"""
    parts = re.split(r'(?<!\\),', dn.strip())
    return ','.join(p.strip().lower() for p in parts if p.strip())


def to_in(dn, side):
    """把某一台 AD 的 DN 轉成內網 DN（比對鍵一律用內網的寫法）"""
    d = ndn(dn)
    s = DOM[side]
    return d[:-len(s)] + DOM['in'] if d.endswith(s) else d


def rdn_value(dn):
    first = re.split(r'(?<!\\),', dn)[0]
    return first.split('=', 1)[1] if '=' in first else first


def parse_ldif(path):
    entries = []
    if not os.path.exists(path):
        return entries
    cur = None
    last = None
    with open(path, encoding='utf-8', errors='replace') as f:
        for raw in f:
            line = raw.rstrip('\n')
            if line.startswith('#'):
                continue
            if not line.strip():
                if cur:
                    entries.append(cur)
                cur, last = None, None
                continue
            if line.startswith(' ') and cur is not None and last:   # 續行（ldif-wrap=no 時不會出現）
                cur[last][-1] += line[1:]
                continue
            m = re.match(r'^([^:]+)(::?) ?(.*)$', line)
            if not m:
                continue
            name, sep, val = m.group(1).lower(), m.group(2), m.group(3)
            if sep == '::':
                try:
                    val = base64.b64decode(val).decode('utf-8')
                except Exception:
                    val = '<binary>'
            if name == 'dn':
                cur = {'dn': [val]}
            elif cur is not None:
                cur.setdefault(name, []).append(val)
            last = name
    if cur:
        entries.append(cur)
    return entries


def classify(e):
    oc = [v.lower() for v in e.get('objectclass', [])]
    if 'organizationalunit' in oc:
        return 'ou'
    if 'group' in oc:
        return 'group'
    if 'user' in oc and 'computer' not in oc:
        return 'person'
    return None


def load_ad(path, side):
    """回傳 {'ou': {內網DN: entry}, 'group': {cn: entry}, 'person': {cn: entry}}，entry 已含正規化的值"""
    res = {'ou': {}, 'group': {}, 'person': {}}
    for e in parse_ldif(path):
        t = classify(e)
        if not t:
            continue
        e['_side'] = side
        e['_dn'] = ndn(e['dn'][0])
        if t == 'ou':
            res['ou'][to_in(e['dn'][0], side)] = e
        else:
            cn = (e.get('cn') or [rdn_value(e['dn'][0])])[0].lower()
            res[t][cn] = e
    return res


def norm(e, attr, side, groups_scope=None):
    """取正規化後的欄位值（字串）"""
    if attr == 'dn':
        return to_in(e['dn'][0], side)
    vals = [v.strip() for v in e.get(attr, [])]
    if attr == 'memberof':
        out = []
        for v in vals:
            d = to_in(v, side)
            if groups_scope is None or d.endswith(groups_scope):
                out.append(d)
        return ';'.join(sorted(out))
    if attr == 'useraccountcontrol':
        return str(int(vals[0]) & ~UAC_COMPUTED) if vals else ''
    if attr == 'accountexpires':
        v = vals[0] if vals else ''
        # 舊 202 經 Timestamp 轉換寫入的「永不到期」會差幾位（9223372036854770000 之類），實際上同樣是永不到期
        if v in NEVER or int(v) >= NEAR_NEVER:
            return 'never'
        return str(int(v) // 10000)   # 精度到毫秒（程式以 Timestamp 傳遞）
    if attr == 'userprincipalname':
        v = vals[0].lower() if vals else ''
        for s, suffix in UPN.items():
            if v.endswith(suffix):
                return v[:-len(suffix)] + UPN['in']
        return v
    if attr in ('samaccountname',):
        return vals[0].lower() if vals else ''
    return '|'.join(sorted(vals))


def read_tsv(path, cols):
    rows = {}
    if not os.path.exists(path):
        return rows
    with open(path, encoding='utf-8') as f:
        for line in f:
            p = line.rstrip('\n').split('|')
            if len(p) < len(cols):
                continue
            r = dict(zip(cols, p))
            rows[r['cn'].lower()] = r
    return rows


def compare(tag, ref, ref_side, tgt, tgt_side, attrs, kind, required, skip=lambda k: False,
            special=None, scope=None, tscope='same', xform=None, extra_ok=lambda k, t: False):
    """ref → tgt：缺少、多出、欄位不同；回傳差異字串集合
    scope：來源要比的範圍；tscope：目標「多出」的判斷範圍（預設同 scope，None 表示目標全部）
    xform：來源值套用業務規則後才是預期值；extra_ok：目標多出但屬於既定規則的物件"""
    if tscope == 'same':
        tscope = scope
    diffs = set()
    for key, e in ref.items():
        if scope and not scope(key, e):
            continue
        if skip(key):
            continue
        t = tgt.get(key)
        if t is None:
            if required(key, e):
                diffs.add('%s %s %s : 缺少' % (tag, kind, key))
            continue
        for a in attrs:
            if special and a in special:
                exp = special[a](key, e)
                got = norm(t, a, tgt_side, MOF_IN)
            else:
                exp = norm(e, a, ref_side, MOF_IN)
                got = norm(t, a, tgt_side, MOF_IN)
            if xform:
                exp = xform(a, key, e, exp)
            if exp != got:
                diffs.add('%s %s %s %s : %s=%r %s=%r' % (tag, kind, key, a, ref_side, exp, tgt_side, got))
    for key, t in tgt.items():
        if key in ref or skip(key):
            continue
        if tscope and not tscope(key, t):
            continue
        if extra_ok(key, t):
            continue
        diffs.add('%s %s %s : 多出（來源沒有）' % (tag, kind, key))
    return diffs


def main():
    rd = sys.argv[1]
    prev = sys.argv[2] if len(sys.argv) > 2 and sys.argv[2] != '-' else None
    base = sys.argv[3] if len(sys.argv) > 3 and sys.argv[3] != '-' else None
    j = lambda *p: os.path.join(rd, *p)

    ad = {s: load_ad(j('%s.ldif' % s), s) for s in ('in', 'ex', 'mirror', 'trans', 'pc')}
    # 內網 DB（placeholder=inner）、外網 external_details、外網 details（placeholder=external）
    db_in = read_tsv(j('db_in.tsv'), ['cn', 'ext1', 'guid', 'pwd'])
    db_ext = read_tsv(j('db_ext.tsv'), ['cn', 'ext1', 'guid', 'pwd', 'dn'])
    db_det = read_tsv(j('db_det.tsv'), ['cn', 'guid', 'pwd'])
    excluded = set()
    if os.path.exists(j('exclude.txt')):
        excluded = {l.strip().lower() for l in open(j('exclude.txt'), encoding='utf-8') if l.strip()}
    excluded |= {k for k, r in db_ext.items() if r['guid'] == '-2'}

    in_mof = lambda k, e: e['_dn'].endswith(MOF_IN) or to_in(e['dn'][0], e['_side']).endswith(MOF_IN)
    diffs = set()
    prev_ex = load_ad(os.path.join(prev, 'ex.ldif'), 'ex') if prev else None

    # ---------- P1 內網 → 外網 ----------
    ext_ok = lambda k: k in db_ext and db_ext[k]['ext1'] == '1' and db_ext[k]['pwd'] == '1' \
        and db_ext[k]['guid'] not in ('-1', '-2')
    # 外網不刪 OU / 群組（舊流程沒有刪除）：內網刪掉後外網保留的不算多出；本輪才在外網新出現的仍算
    kept = lambda kind: (lambda k, t: prev_ex is not None and k in prev_ex[kind])
    diffs |= compare('P1', ad['in']['ou'], 'in', ad['ex']['ou'], 'ex', OATTRS, 'ou',
                     lambda k, e: True, scope=lambda k, e: k.endswith(MOF_IN), extra_ok=kept('ou'))
    # 外網新增 OU 時會自動建立同名的萬用群組（OrganizationUnitSyncService），內網還沒建群組前外網先有：不算多出
    in_ou_names = {rdn_value(d) for d in ad['in']['ou']}
    auto_group = lambda k, t: k in in_ou_names and ndn(t['dn'][0]).startswith('cn=%s,ou=%s,' % (k, k))
    # 202 不同步群組 memberOf（GroupSyncService：內外網群組巢狀可能管理方式不同），P1 不比群組 memberOf
    p1_gattrs = [a for a in GATTRS if a != 'memberof']
    diffs |= compare('P1', ad['in']['group'], 'in', ad['ex']['group'], 'ex', p1_gattrs, 'group',
                     lambda k, e: True, scope=in_mof,
                     extra_ok=lambda k, t: auto_group(k, t) or kept('group')(k, t))
    # 內網刪除的帳號：外網先標記停用（514 / DELETE），下一輪 204 才刪：external_details 為 -1 時外網還在不算多出
    pending_del = lambda k, t: k in db_ext and db_ext[k]['guid'] == '-1'
    diffs |= compare('P1', ad['in']['person'], 'in', ad['ex']['person'], 'ex', PATTRS, 'person',
                     lambda k, e: ext_ok(k), skip=lambda k: k in excluded, scope=in_mof, xform=ex_rules,
                     extra_ok=pending_del)

    # ---------- P2 外網 → 鏡像 ----------
    # 鏡像要等外網 details 有密碼才建帳號；外網本輪才新增的帳號，interceptor 重試（每 10 分鐘）的時間點
    # 不一定在 206 之前 → 本輪鏡像有沒有都可以，下一輪才「必須存在」（初始輪沒有前一輪，全部必須存在）
    det_ok = lambda k: k in db_det and db_det[k]['pwd'] == '1' and db_det[k]['guid'] not in ('-1', '-2') \
        and (prev_ex is None or k in prev_ex['person'])
    diffs |= compare('P2', ad['ex']['ou'], 'ex', ad['mirror']['ou'], 'mirror', OATTRS, 'ou',
                     lambda k, e: True, scope=lambda k, e: k.endswith(MOF_IN))
    diffs |= compare('P2', ad['ex']['group'], 'ex', ad['mirror']['group'], 'mirror', GATTRS, 'group',
                     lambda k, e: True, scope=in_mof)
    diffs |= compare('P2', ad['ex']['person'], 'ex', ad['mirror']['person'], 'mirror', PATTRS, 'person',
                     lambda k, e: det_ok(k), skip=lambda k: k in excluded, scope=in_mof)

    # ---------- P3 內網 → 匯整 ----------
    tattrs = [a for a in PATTRS if a != 'memberof']
    # 匯整 AD 的 DN 是扁平的 CN=<cn>,OU=AHBDE：norm(dn) 轉成內網寫法後為 cn=<cn>,ou=ahbde,dc=intbca,...
    special = {'dn': lambda k, e: 'cn=%s,ou=ahbde,%s' % (k, DOM['in']),
               'userprincipalname': lambda k, e: k + UPN['in']}
    trans_persons = {k: v for k, v in ad['trans']['person'].items() if v['_dn'].endswith(TRANS_MOF)}
    diffs |= compare('P3', ad['in']['person'], 'in', trans_persons, 'trans', tattrs, 'person',
                     lambda k, e: ext_ok(k), skip=lambda k: k in excluded, special=special, scope=in_mof,
                     tscope=None, xform=ex_rules)

    # ---------- 新增 / 消失的差異 ----------
    prev_diffs = set(json.load(open(os.path.join(prev, 'diffs.json'), encoding='utf-8'))) if prev else set()
    new_d = sorted(diffs - prev_diffs)
    gone_d = sorted(prev_diffs - diffs)
    json.dump(sorted(diffs), open(j('diffs.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=0)

    fails = []
    notes = []

    # ---------- 情境預期 ----------
    if os.path.exists(j('expects.txt')):
        for line in open(j('expects.txt'), encoding='utf-8'):
            p = line.rstrip('\n').split(' ', 4)
            if len(p) < 4 or line.startswith('#'):
                continue
            side, kind, key, attr = p[0], p[1], p[2], p[3]
            val = p[4] if len(p) > 4 else ''
            k = ndn(key) if kind == 'ou' else key.lower()
            objs = ad[side][kind]
            if side == 'trans' and kind == 'person':
                objs = trans_persons
            e = objs.get(k)
            if attr == '@absent':
                ok = e is None
                got = 'present' if e else 'absent'
            elif attr == '@present':
                ok = e is not None
                got = 'present' if e else 'absent'
            elif e is None:
                ok, got = False, 'absent'
            else:
                got = norm(e, attr.lower(), side, MOF_IN)
                want = val
                if attr.lower() == 'dn' or attr.lower() == 'memberof':
                    want = ';'.join(sorted(ndn(x) for x in val.split(';') if x)) if val else ''
                elif attr.lower() == 'userprincipalname':
                    want = val.lower()
                elif attr.lower() == 'samaccountname':
                    want = val.lower()
                elif attr.lower() == 'accountexpires':
                    want = 'never' if val in NEVER or val == 'never' else str(int(val) // 10000)
                elif attr.lower() == 'useraccountcontrol':
                    want = str(int(val) & ~UAC_COMPUTED)
                ok = got == want
                if not ok:
                    got = '%r（預期 %r）' % (got, want)
            (notes if ok else fails).append('預期 %s %s %s %s%s → %s' % (
                side, kind, key, attr, (' ' + val) if val else '', 'OK' if ok else got))

    # ---------- 密碼 bind ----------
    if os.path.exists(j('binds.txt')):
        for line in open(j('binds.txt'), encoding='utf-8'):
            p = line.split()
            if len(p) < 4:
                continue
            ok = p[2] == p[3]
            (notes if ok else fails).append('登入 %s %s → %s（預期 %s）' % (p[0], p[1], p[2], p[3]))

    # ---------- job：exit、新的 ERROR、多餘操作 ----------
    keys = set()
    if os.path.exists(j('keys.txt')):
        keys = {l.strip().lower() for l in open(j('keys.txt'), encoding='utf-8') if l.strip()}
    allow_err = os.path.exists(j('allow-errors'))
    base_err = {}
    if base and os.path.exists(os.path.join(base, 'errors.json')):
        base_err = json.load(open(os.path.join(base, 'errors.json'), encoding='utf-8'))
    known_ops = set()
    if os.path.exists(j('known-ops.json')):
        known_ops = set(json.load(open(j('known-ops.json'), encoding='utf-8')))
    errors = {}
    ops = []
    extra_ops = []
    if os.path.exists(j('jobs.txt')):
        for line in open(j('jobs.txt'), encoding='utf-8'):
            p = line.rstrip('\n').split('\t')
            if len(p) < 3:
                continue
            job, rc, log = p
            if rc != '0':
                fails.append('job %s exit=%s' % (job, rc))
            if not os.path.exists(log):
                continue
            sig = set()
            for l in open(log, encoding='utf-8', errors='replace'):
                if ' ERROR ' in l and 'LevelChange' not in l:
                    s = re.sub(r'\d', '#', l.split(' ERROR ', 1)[1].strip())[:160]
                    sig.add(s)
                if '(Dryrun : false)' in l:
                    body = l.split('(Dryrun : false)', 1)[1].strip()
                    names = {m.group(2).lower() for m in re.finditer(r'(?i)\b(cn|ou)=([^,<>\s)]+)', body)}
                    words = ' '.join(body.split()[:2])
                    opsig = '%s | %s | %s' % (job, words, ','.join(sorted(names)))
                    ops.append(opsig)
                    if not (names & keys) and opsig not in known_ops:
                        extra_ops.append(opsig + ' | ' + body[:200])
            errors[job] = sorted(sig)
            new_err = sorted(sig - set(base_err.get(job, [])))
            for s in new_err:
                (notes if allow_err else fails).append('新的 ERROR [%s] %s' % (job, s))
    json.dump(errors, open(j('errors.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    json.dump(ops, open(j('ops.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=0)
    if not os.path.exists(j('no-op-check')):
        for o in extra_ops:
            fails.append('多餘操作 ' + o)

    for d in new_d:
        fails.append('新差異 ' + d)
    for d in gone_d:
        notes.append('差異消失 ' + d)

    status = 'PASS' if not fails else 'FAIL'
    with open(j('report.txt'), 'w', encoding='utf-8') as f:
        f.write('%s  差異總數=%d（新增 %d、消失 %d）操作=%d\n' % (status, len(diffs), len(new_d), len(gone_d), len(ops)))
        for x in fails:
            f.write('  ✗ ' + x + '\n')
        for x in notes:
            f.write('  ✓ ' + x + '\n')
        if ops:
            f.write('  操作：\n')
            for o in ops:
                f.write('    ' + o + '\n')
    print(open(j('report.txt'), encoding='utf-8').read(), end='')
    sys.exit(0 if not fails else 1)


if __name__ == '__main__':
    main()
