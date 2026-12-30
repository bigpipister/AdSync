#!/bin/bash
# e2e 情境：每個情境 = 一輪，只在內網 AD 做一種異動（由 e2e.sh source，依 SCENARIOS 順序執行）
# 每個 s_<id> 做三件事：desc 說明、key 本輪會被動到的物件名稱、內網異動；再以 chkp/chkg/chko/present/absent/bindchk 寫預期
# 預期值一律寫「內網的值」，驗證時各台 AD 的 DN / UPN 會自動轉換
# 測試物件都建在 OU=B01Z000（B01ROOT 底下），名稱 B01Z* / NBZ* 不會與 seed 資料重複
#
# 不測的異動（正式環境不會發生，程式也沒有對應邏輯）：
#   cn / sAMAccountName 異動（= 員編，員工離職員編即棄用）、群組單獨換 OU（OU 搬移時會在 OU 下重建群組）、
#   OU 改名、清空 sn
# 既定行為（照實際行為寫預期）：
#   新帳號：202 建立當下 interceptor 在 details 還找不到帳號（每 10 分鐘重試），206 要等 details 有密碼，
#           鏡像下一輪才建立（late_mirror）；下一輪 203 可能再重設一次同樣的密碼
#   刪除帳號：當輪 202 標記外網 514 / DELETE（鏡像同步停用），下一輪 201 掃到後 204 才刪除，206 跟著刪（late_delete）
#   刪除群組 / OU：外網不刪（舊流程沒有刪群組 / OU），鏡像以外網為來源也保留
#   群組 memberOf：202 不同步群組的 memberOf（GroupSyncService 註解），外網維持原本巢狀

B01="OU=B01,OU=B01ROOT,OU=MOF,$IN"
ZA="OU=B01Z000,$B01"; ZA1="OU=B01Z001,$ZA"; ZA2="OU=B01Z002,$ZA"
E00="OU=B011E00,$B01"                                  # OU 搬移的目的地（seed 既有）
BEL="OU=BELN635,OU=BELN6,OU=BELROOT,OU=MOF,$IN"        # 跨區搬移的目的地（seed 既有）
GB01="CN=B01,$B01"
GA="CN=B01Z000,$ZA"; GA1="CN=B01Z001,$ZA1"; GA2="CN=B01Z002,$ZA2"
P1=NBZ0001; P2=NBZ0002; P3=NBZ0003
P1DN="CN=$P1,$ZA1"; P2DN="CN=$P2,$ZA2"; P3DN="CN=$P3,$ZA1"
P1DN2="CN=$P1,$ZA2"                                    # p1-move 之後 P1 在 ZA2（可從中間接著跑，不用變數記狀態）
DEPT1='B01Z001測試一股'; DEPT2='B01Z002測試二股'

SCENARIOS=(
  idle
  ou-add ou-add-child1 ou-add-child2 ou-dispname ou-dispname-del ou-dispname-set
  grp-add grp-add-child1 grp-add-child2 grp-dispname grp-dispname-del
  grp-ext10 grp-ext11 grp-ext12 grp-ext13 grp-ext14 grp-ext15 grp-ext15-del grp-ext15-set
  p1-add p2-add p3-add-nopwd p3-pwd-first
  p1-employeeid p1-sn p1-ou p1-ext2 p1-title p1-department
  p1-ext10 p1-ext11 p1-ext12 p1-ext13 p1-ext14 p1-ext15
  p1-displayname p1-pager p1-userparameters p1-expires-set p1-expires-never
  p1-upn p1-upn-restore
  p1-uac-disable p1-uac-enable p1-uac-noexpire p1-uac-normal
  p1-employeeid-del p1-title-del p1-department-del p1-ext2-del p1-ext10-del
  p1-displayname-del p1-pager-del p1-ou-del p1-userparameters-del
  p1-member-add p1-member-del grp-nest-del grp-nest-add
  p1-pwd p1-pwd-again
  p3-ext1-0 p3-ext1-1
  p2-exclude p2-excluded-title p2-unexclude
  p1-move p2-move-region p2-move-back
  ou-move ou-move-back
  p3-del p1-del p2-del grp-del-child1 grp-del-child2 grp-del
  ou-del-child1 ou-del-child2 ou-del
  idle-final
)

# ---------- 共用 ----------
mkou() {  # $1=DN $2=displayName
  printf 'dn: %s\nchangetype: add\nobjectClass: organizationalUnit\nou: %s\ndisplayName: %s\n' \
    "$1" "$(echo "$1" | sed -E 's/^OU=([^,]+),.*/\1/')" "$2" | inldif
}
mkgroup() {  # $1=cn $2=所在 OU DN $3=displayName $4=上層群組 DN
  local dn="CN=$1,$2"
  { printf 'dn: %s\nchangetype: add\nobjectClass: group\ncn: %s\nsAMAccountName: %s\ngroupType: -2147483640\ndisplayName: %s\n' \
      "$dn" "$1" "$1" "$3"
    for i in 10 11 12 13 14 15; do printf 'extensionAttribute%s: %s\n' "$i" "$3"; done; } | inldif
  [ -n "$4" ] && inmember add "$4" "$dn"
}
# 欄位形狀比照實際匯出（idm-doc/IDM exported data/ADUsers_Export.csv）：
#   cn = sAMAccountName = 員編（NBxxxxx）、sn = 中文姓名、givenName 空、displayName = 姓名(員編)、
#   employeeID = 員編去掉 NB、department 與 extensionAttribute10~15 = 單位代碼+單位名稱、accountExpires 為實際日期
mkperson() {  # $1=cn $2=所在 OU DN $3=中文姓名 $4=部門 $5=所屬群組 DN
  local dn="CN=$1,$2" ou_rel
  ou_rel=$(echo "$2" | sed -E "s/,$IN\$//")
  # samba-tool 有帶 --surname 時預設拿姓名當 CN，要指定以帳號當 CN
  intool user create "$1" 'E2e#Init2026' --userou="$ou_rel" --surname="$3" --use-username-as-cn
  { printf 'dn: %s\nchangetype: modify\n' "$dn"
    printf 'replace: displayName\ndisplayName: %s(%s)\n-\n' "$3" "$1"
    printf 'replace: employeeID\nemployeeID: %s\n-\n' "${1#NB}"
    printf 'replace: title\ntitle: 科員\n-\n'
    printf 'replace: department\ndepartment: %s\n-\n' "$4"
    printf 'replace: extensionAttribute1\nextensionAttribute1: 1\n-\n'
    printf 'replace: extensionAttribute2\nextensionAttribute2: 1\n-\n'
    for i in 10 11 12 13 14 15; do printf 'replace: extensionAttribute%s\nextensionAttribute%s: %s\n-\n' "$i" "$i" "$4"; done
    printf 'replace: pager\npager: 1\n-\n'
    printf 'replace: accountExpires\naccountExpires: 136169567990000000\n'; } | inldif
  printf 'dn: %s\nchangetype: modify\nreplace: userParameters\nuserParameters: ACTIVE\n' "$dn" | inldb
  [ -n "$5" ] && inmember add "$5" "$dn"
}
# 帳號單一欄位修改：$1=情境說明 $2=cn $3=DN $4=屬性 $5=值 $6=要驗證的 AD（預設 ex mirror trans）
pmod() { desc "$1"; key "$2"; inset "$3" "$4" "$5"; chkp "$2" "$4" "$5" "$6"; }
pclr() { desc "$1"; key "$2"; indel "$3" "$4"; chkp "$2" "$4" '' "$5"; }
# 上一輪新增到外網的帳號，本輪鏡像才建立（本輪也會看到它的 206 新增、203 重設密碼）
late_mirror() { key "$1"; present person "$1" mirror; bindchk "$1" mirror; }
# 上一輪刪除的帳號：本輪外網 204 刪除、206 跟著刪除
late_delete() { key "$1"; absent person "$1" 'ex mirror'; }
# 刪除帳號當輪：匯整直接刪除；外網、鏡像先停用標記
pdel() {  # $1=cn $2=內網 DN
  indelete "$2"; absent person "$1" trans
  chkp "$1" userAccountControl 514 'ex mirror'; chkp "$1" userParameters DELETE 'ex mirror'
}

# ---------- 無異動（冪等：不應有任何操作）----------
s_idle()       { desc "無異動：各 job 不應有任何操作"; }
s_idle-final() { desc "全部情境後無異動：各 job 不應有任何操作"; }

# ---------- OU ----------
s_ou-add()        { desc "新增 OU（含 displayName）"; key B01Z000; mkou "$ZA" 'B01Z000E2E測試科'
                    present ou "$ZA"; chko "$ZA" displayName 'B01Z000E2E測試科'; }
s_ou-add-child1() { desc "新增下層 OU"; key B01Z001; mkou "$ZA1" "$DEPT1"; present ou "$ZA1"; }
s_ou-add-child2() { desc "新增第二個下層 OU"; key B01Z002; mkou "$ZA2" "$DEPT2"; present ou "$ZA2"; }
s_ou-dispname()   { desc "修改 OU displayName"; key B01Z000; inset "$ZA" displayName 'B01Z000E2E測試科(改)'
                    chko "$ZA" displayName 'B01Z000E2E測試科(改)'; }
s_ou-dispname-del() { desc "清空 OU displayName"; key B01Z001; indel "$ZA1" displayName; chko "$ZA1" displayName ''; }
s_ou-dispname-set() { desc "OU displayName 由空白補值"; key B01Z001; inset "$ZA1" displayName "$DEPT1"
                      chko "$ZA1" displayName "$DEPT1"; }

# ---------- 群組 ----------
s_grp-add()        { desc "新增群組（並加入上層群組 B01）"; key B01Z000 B01; mkgroup B01Z000 "$ZA" 'B01Z000E2E測試科' "$GB01"
                     present group B01Z000; chkg B01Z000 memberOf "$GB01"; }
s_grp-add-child1() { desc "新增下層群組（並加入上層群組 B01Z000）"; key B01Z001 B01Z000; mkgroup B01Z001 "$ZA1" "$DEPT1" "$GA"
                     present group B01Z001; chkg B01Z001 memberOf "$GA"; }
s_grp-add-child2() { desc "新增第二個下層群組"; key B01Z002 B01Z000; mkgroup B01Z002 "$ZA2" "$DEPT2" "$GA"
                     present group B01Z002; chkg B01Z002 memberOf "$GA"; }
s_grp-dispname()     { desc "修改群組 displayName"; key B01Z001; inset "$GA1" displayName "${DEPT1}(改)"; chkg B01Z001 displayName "${DEPT1}(改)"; }
s_grp-dispname-del() { desc "清空群組 displayName"; key B01Z001; indel "$GA1" displayName; chkg B01Z001 displayName ''; }
grp_ext() { desc "修改群組 extensionAttribute$1"; key B01Z001; inset "$GA1" "extensionAttribute$1" "${DEPT1}X$1"
            chkg B01Z001 "extensionAttribute$1" "${DEPT1}X$1"; }
s_grp-ext10() { grp_ext 10; }; s_grp-ext11() { grp_ext 11; }; s_grp-ext12() { grp_ext 12; }
s_grp-ext13() { grp_ext 13; }; s_grp-ext14() { grp_ext 14; }; s_grp-ext15() { grp_ext 15; }
s_grp-ext15-del() { desc "清空群組 extensionAttribute15"; key B01Z001; indel "$GA1" extensionAttribute15; chkg B01Z001 extensionAttribute15 ''; }
s_grp-ext15-set() { desc "群組 extensionAttribute15 由空白補值"; key B01Z001; inset "$GA1" extensionAttribute15 "$DEPT1"
                    chkg B01Z001 extensionAttribute15 "$DEPT1"; }

# ---------- 新增帳號 ----------
s_p1-add() {
  desc "新增帳號（有攔截到密碼、加入 OU 群組）"; key $P1 B01Z001
  mkperson $P1 "$ZA1" '測試一' "$DEPT1" "$GA1"; pwd_after_scan $P1 'E2e#Pass0001'
  present person $P1 'ex trans'; chkp $P1 memberOf "$GA1" ex; bindchk $P1 'ex trans'
}
s_p2-add() {
  desc "新增第二個帳號（上一輪的帳號鏡像建立）"; key $P2 B01Z002
  mkperson $P2 "$ZA2" '測試二' "$DEPT2" "$GA2"; pwd_after_scan $P2 'E2e#Pass0002'
  present person $P2 'ex trans'; bindchk $P2 'ex trans'
  late_mirror $P1; chkp $P1 memberOf "$GA1" mirror
}
s_p3-add-nopwd() {
  desc "新增帳號但尚未攔截到密碼：外網、鏡像、匯整都不應建立"; key $P3 B01Z001
  mkperson $P3 "$ZA1" '測試三' "$DEPT1" "$GA1"
  absent person $P3 'ex mirror trans'
  late_mirror $P2
}
s_p3-pwd-first() {
  desc "上一輪的帳號第一次攔截到密碼：外網、匯整建立"; key $P3 B01Z001
  inpwd $P3 'E2e#Pass0003'
  present person $P3 'ex trans'; bindchk $P3 'ex trans'
}

# ---------- 帳號欄位：修改 ----------
s_p1-employeeid()  { pmod "修改 employeeID（上一輪的帳號鏡像建立）" $P1 "$P1DN" employeeID Z0001A; late_mirror $P3; }
s_p1-sn()          { pmod "修改 sn" $P1 "$P1DN" sn '測試壹'; }
s_p1-ou()          { pmod "修改 ou 屬性" $P1 "$P1DN" ou Z1; }
s_p1-ext2()        { pmod "修改 extensionAttribute2" $P1 "$P1DN" extensionAttribute2 0; }
s_p1-title()       { pmod "修改 title" $P1 "$P1DN" title '科長'; }
s_p1-department()  { pmod "修改 department" $P1 "$P1DN" department "${DEPT1}(改)"; }
p_ext() { pmod "修改 extensionAttribute$1" $P1 "$P1DN" "extensionAttribute$1" "${DEPT1}P$1"; }
s_p1-ext10() { p_ext 10; }; s_p1-ext11() { p_ext 11; }; s_p1-ext12() { p_ext 12; }
s_p1-ext13() { p_ext 13; }; s_p1-ext14() { p_ext 14; }; s_p1-ext15() { p_ext 15; }
s_p1-displayname() { pmod "修改 displayName" $P1 "$P1DN" displayName "測試壹($P1)"; }
s_p1-pager()       { pmod "修改 pager" $P1 "$P1DN" pager 0; }
s_p1-userparameters() {
  desc "修改 userParameters"; key $P1
  printf 'dn: %s\nchangetype: modify\nreplace: userParameters\nuserParameters: E2ETEST\n' "$P1DN" | inldb
  chkp $P1 userParameters E2ETEST
}
s_p1-expires-set()   { pmod "設定帳號到期日（2027-12-31）" $P1 "$P1DN" accountExpires 134746848000000000; }
s_p1-expires-never() { pmod "帳號到期日改回永不到期" $P1 "$P1DN" accountExpires 9223372036854775807; }
# 匯整 AD 的 UPN 固定為 cn@fia.gov.tw，不跟著來源改
s_p1-upn()         { pmod "修改 userPrincipalName" $P1 "$P1DN" userPrincipalName "${P1}X@intbca.gov.tw" 'ex mirror'
                     chkp $P1 userPrincipalName "$P1@intbca.gov.tw" trans; }
s_p1-upn-restore() { pmod "userPrincipalName 改回" $P1 "$P1DN" userPrincipalName "$P1@intbca.gov.tw"; }
s_p1-uac-disable()  { pmod "停用帳號（userAccountControl 514）" $P1 "$P1DN" userAccountControl 514; }
s_p1-uac-enable()   { pmod "啟用帳號（userAccountControl 512）" $P1 "$P1DN" userAccountControl 512; bindchk $P1; }
s_p1-uac-noexpire() { pmod "密碼永不過期（userAccountControl 66048）" $P1 "$P1DN" userAccountControl 66048; }
s_p1-uac-normal()   { pmod "userAccountControl 改回 512" $P1 "$P1DN" userAccountControl 512; }

# ---------- 帳號欄位：清空 ----------
s_p1-employeeid-del()  { pclr "清空 employeeID" $P1 "$P1DN" employeeID; }
s_p1-title-del()       { pclr "清空 title" $P1 "$P1DN" title; }
s_p1-department-del()  { pclr "清空 department" $P1 "$P1DN" department; }
s_p1-ext2-del()        { pclr "清空 extensionAttribute2" $P1 "$P1DN" extensionAttribute2; }
s_p1-ext10-del()       { pclr "清空 extensionAttribute10" $P1 "$P1DN" extensionAttribute10; }
s_p1-displayname-del() { pclr "清空 displayName" $P1 "$P1DN" displayName; }
# 外網規則：pager 一律為 0
s_p1-pager-del()       { desc "清空 pager（外網一律 0）"; key $P1; indel "$P1DN" pager; chkp $P1 pager 0; }
s_p1-ou-del()          { pclr "清空 ou 屬性" $P1 "$P1DN" ou; }
s_p1-userparameters-del() {
  desc "清空 userParameters"; key $P1
  printf 'dn: %s\nchangetype: modify\ndelete: userParameters\n' "$P1DN" | inldb
  chkp $P1 userParameters ''
}

# ---------- 群組成員 ----------
s_p1-member-add() { desc "帳號加入另一個群組"; key $P1 B01Z000; inmember add "$GA" "$P1DN"
                    chkp $P1 memberOf "$GA;$GA1" 'ex mirror'; }
s_p1-member-del() { desc "帳號移出群組"; key $P1 B01Z000; inmember delete "$GA" "$P1DN"
                    chkp $P1 memberOf "$GA1" 'ex mirror'; }
# 202 不同步群組 memberOf：外網、鏡像維持原本的巢狀
s_grp-nest-del()  { desc "群組移出上層群組（外網不同步群組 memberOf，維持原巢狀）"; key B01Z002 B01Z000
                    inmember delete "$GA" "$GA2"; chkg B01Z002 memberOf "$GA"; }
s_grp-nest-add()  { desc "群組加回上層群組"; key B01Z002 B01Z000; inmember add "$GA" "$GA2"
                    chkg B01Z002 memberOf "$GA"; }

# ---------- 密碼 ----------
s_p1-pwd()       { desc "內網改密碼"; key $P1; inpwd $P1 'E2e#Chg0001'; bindchk $P1; }
s_p1-pwd-again() { desc "內網再改一次密碼"; key $P1; inpwd $P1 'E2e#Chg0002'; bindchk $P1; }

# ---------- extensionAttribute1（是否同步到外網）----------
s_p3-ext1-0() { pmod "extensionAttribute1 改 0" $P3 "$P3DN" extensionAttribute1 0; }
s_p3-ext1-1() { pmod "extensionAttribute1 改回 1" $P3 "$P3DN" extensionAttribute1 1; }

# ---------- 排除清單 ----------
s_p2-exclude()        { desc "帳號加入排除清單 (excludepersonfile)"; key $P2; exclude_add $P2
                        present person $P2 'ex mirror trans'; }
s_p2-excluded-title() { desc "排除中的帳號修改 title：外網、鏡像、匯整都不應改"; key $P2; inset "$P2DN" title '排除中'
                        chkp $P2 title '科員'; }
s_p2-unexclude()      { desc "帳號移出排除清單：補上排除期間的修改"; key $P2; exclude_del $P2
                        chkp $P2 title '排除中'; }

# ---------- 搬移 ----------
# 帳號換 OU：比照內網管理程式，帳號搬過去並改為新 OU 群組的成員（移出舊 OU 群組）
GBEL="CN=BELN635,$BEL"
s_p1-move()        { desc "帳號換 OU（同一區）"; key $P1 B01Z001 B01Z002; inmove "$P1DN" "CN=$P1" "$ZA2"
                     inmember delete "$GA1" "$P1DN2"; inmember add "$GA2" "$P1DN2"
                     chkp $P1 dn "$P1DN2" 'ex mirror'; chkp $P1 memberOf "$GA2" 'ex mirror'; }
s_p2-move-region() { desc "帳號跨區搬移（B01ROOT → BELROOT）"; key $P2 B01Z002 BELN635; inmove "$P2DN" "CN=$P2" "$BEL"
                     inmember delete "$GA2" "CN=$P2,$BEL"; inmember add "$GBEL" "CN=$P2,$BEL"
                     chkp $P2 dn "CN=$P2,$BEL" 'ex mirror'; chkp $P2 memberOf "$GBEL" 'ex mirror'; }
s_p2-move-back()   { desc "帳號搬回原區"; key $P2 B01Z002 BELN635; inmove "CN=$P2,$BEL" "CN=$P2" "$ZA2"
                     inmember delete "$GBEL" "$P2DN"; inmember add "$GA2" "$P2DN"
                     chkp $P2 dn "$P2DN" 'ex mirror'; chkp $P2 memberOf "$GA2" 'ex mirror'; }
# OU 搬移：外網 202 先搬 OU（底下物件一起搬），之後逐一搬帳號時舊 DN 已不存在 → ERROR（既有行為，下一輪掃描校正）
s_ou-move() {
  desc "OU 搬到別的上層（含底下的帳號、群組）"; key B01Z002 B011E00 $P1 $P2 B01Z000; allow_errors
  inmove "$ZA2" OU=B01Z002 "$E00"
  present ou "OU=B01Z002,$E00"; absent ou "$ZA2"
  chkp $P2 dn "CN=$P2,OU=B01Z002,$E00" 'ex mirror'; chkg B01Z002 dn "CN=B01Z002,OU=B01Z002,$E00"
}
s_ou-move-back() {
  desc "OU 搬回原上層"; key B01Z002 B011E00 $P1 $P2 B01Z000; allow_errors
  inmove "OU=B01Z002,$E00" OU=B01Z002 "$ZA"
  present ou "$ZA2"; absent ou "OU=B01Z002,$E00"; chkp $P2 dn "$P2DN" 'ex mirror'
}

# ---------- 刪除 ----------
# 帳號：當輪外網、鏡像停用標記、匯整刪除；下一輪外網、鏡像刪除
s_p3-del() { desc "刪除帳號（外網、鏡像先停用，下一輪刪除）"; key $P3 B01Z001; pdel $P3 "$P3DN"; }
s_p1-del() { desc "刪除帳號（上一輪的帳號外網、鏡像刪除）"; key $P1 B01Z002 B01Z001; pdel $P1 "$P1DN2"; late_delete $P3; }
s_p2-del() { desc "刪除帳號（上一輪的帳號外網、鏡像刪除）"; key $P2 B01Z002; pdel $P2 "$P2DN"; late_delete $P1; }
# 群組、OU：外網不刪，鏡像以外網為來源也保留
s_grp-del-child1() { desc "刪除群組（外網、鏡像保留；上一輪的帳號外網、鏡像刪除）"; key B01Z001 B01Z000
                     indelete "$GA1"; present group B01Z001; late_delete $P2; }
s_grp-del-child2() { desc "刪除群組（外網、鏡像保留）"; key B01Z002 B01Z000; indelete "$GA2"; present group B01Z002; }
s_grp-del()        { desc "刪除群組（外網、鏡像保留）"; key B01Z000 B01; indelete "$GA"; present group B01Z000; }
s_ou-del-child1()  { desc "刪除 OU（外網、鏡像保留）"; key B01Z001; indelete "$ZA1"; present ou "$ZA1"; }
s_ou-del-child2()  { desc "刪除 OU（外網、鏡像保留）"; key B01Z002; indelete "$ZA2"; present ou "$ZA2"; }
s_ou-del()         { desc "刪除 OU（外網、鏡像保留）"; key B01Z000; indelete "$ZA"; present ou "$ZA"; }

# ======================================================================================================
# 內網 PC 用新 AD（E2E_PC=1 才執行，接在上面的情境之後）：密碼落地與回寫
#   主 AD (samba-in) 的密碼記在 details、新 AD (samba-pc) 的密碼記在 connector_space_ad_person_mirror_pwd，以 hash 比對：
#   details 較新 → 內網 206 寫入新 AD；鏡像密碼表較新 → 內網 203 -mirror 回寫主 AD → 主 AD 的攔截更新 details → 照原流程到外網
# 每次改密碼後都接一輪「無異動」：不應有任何操作，驗證程式寫入觸發的攔截不會造成每輪重寫
# 既定行為：
#   新帳號：內網 206 的來源是內網 details，當輪就建立在新 AD（外網鏡像仍晚一輪）
#   刪除帳號：內網 204 標記 -1 後，內網 206 當輪就從新 AD 刪除（外網仍是先停用、下一輪刪除）
#   鏡像密碼表的資料列不會隨帳號刪除而清掉（203 回寫時略過已標記刪除的帳號）
ZP="OU=B01Z900,$B01"; GP="CN=B01Z900,$ZP"
P9=NBZ0009; P9DN="CN=$P9,$ZP"
DEPT9='B01Z900新AD測試股'
ALLADS='in pc ex mirror trans'

PC_SCENARIOS=(
  pc-ou pc-grp
  pc-add pc-settle pc-idle
  pc-pwd-main pc-idle-main
  pc-pwd-pc pc-idle-pc
  pc-pwd-both pc-idle-both
  pc-del pc-del-settle pc-grp-del pc-ou-del pc-idle-final
)

s_pc-ou()  { desc "[新AD] 新增 OU"; key B01Z900; mkou "$ZP" "$DEPT9"; present ou "$ZP" 'ex mirror pc'; }
s_pc-grp() { desc "[新AD] 新增群組（並加入上層群組 B01）"; key B01Z900 B01; mkgroup B01Z900 "$ZP" "$DEPT9" "$GB01"
             present group B01Z900 'ex mirror pc'; }
s_pc-add() {
  desc "[新AD] 新增帳號：內網 206 當輪建立在新 AD，密碼與主 AD 相同"; key $P9 B01Z900
  mkperson $P9 "$ZP" '測試九' "$DEPT9" "$GP"; pwd_after_scan $P9 'E2e#Pc00001'
  present person $P9 'pc ex trans'; chkp $P9 memberOf "$GP" 'pc ex'; bindchk $P9 'in pc ex trans'
}
s_pc-settle() { desc "[新AD] 無異動（上一輪的帳號外網鏡像建立）"; late_mirror $P9; bindchk $P9 'in pc'; }
s_pc-idle()   { desc "[新AD] 無異動：新帳號建立後不應再有任何操作"; }
s_pc-pwd-main() {
  desc "[新AD] 主 AD 改密碼（YBD／SSO 端）：206 寫入新 AD，各台都能以新密碼登入"; key $P9
  inpwd $P9 'E2e#Pc00002'; bindchk $P9 "$ALLADS"
}
s_pc-idle-main() { desc "[新AD] 無異動：206 寫入新 AD 觸發的攔截不應造成重寫"; }
s_pc-pwd-pc() {
  desc "[新AD] 在新 AD 改密碼（PC 端）：203 回寫主 AD，再同步到外網，各台都能以新密碼登入"; key $P9
  pcpwd $P9 'E2e#Pc00003'; bindchk $P9 "$ALLADS"
}
s_pc-idle-pc() { desc "[新AD] 無異動：203 回寫主 AD 觸發的攔截不應造成重寫"; }
s_pc-pwd-both() {
  desc "[新AD] 主 AD 先改、新 AD 後改：以較新的（新 AD）為準"; key $P9
  inpwd $P9 'E2e#Pc00004'; sleep 3; pcpwd $P9 'E2e#Pc00005'; bindchk $P9 "$ALLADS"
}
s_pc-idle-both() { desc "[新AD] 無異動：兩邊都改過之後不應再有任何操作"; }
s_pc-del() {
  desc "[新AD] 刪除帳號：新 AD 當輪刪除（外網、鏡像先停用，下一輪刪除）"; key $P9 B01Z900
  pdel $P9 "$P9DN"; absent person $P9 pc
}
s_pc-del-settle() { desc "[新AD] 無異動（上一輪的帳號外網、鏡像刪除）"; late_delete $P9; }
s_pc-grp-del()    { desc "[新AD] 刪除群組（外網、鏡像保留）"; key B01Z900 B01; indelete "$GP"; present group B01Z900; }
s_pc-ou-del()     { desc "[新AD] 刪除 OU（外網、鏡像保留）"; key B01Z900; indelete "$ZP"; present ou "$ZP"; }
s_pc-idle-final() { desc "[新AD] 全部情境後無異動：各 job 不應有任何操作"; }
