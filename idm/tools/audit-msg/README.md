# audit_by_account.py：檢測信稽核紀錄依帳號整理

讀取 Jenkins「系統檢測」寄出的「IDM 帳號同步檢測」郵件（Outlook 另存的 `.msg`），
把「稽核紀錄（昨天）」依帳號（員編）整理成時間軸，查某個員編當天發生過哪些異動。

只用 Python 標準函式庫（3.8 以上），不需安裝套件。

## 用法

```
python audit_by_account.py 信件.msg                     全部帳號的時間軸
python audit_by_account.py 信件.msg -u NE51584 NE50256   只看指定員編
python audit_by_account.py 信件.msg --summary            帳號一覽（動作次數、注意事項）
python audit_by_account.py *.msg --html 報表.html         多封信合併，另存 HTML
```

- 可一次讀多封信（例如連續幾天），重複的紀錄只列一次；跨日的事件（前一天新增、隔天才補設密碼）合併後才看得完整。
- `.msg` 也可以換成信件另存的純文字檔（`.txt`）。

## 整理方式

| 稽核紀錄 | 歸到哪個帳號 | 顯示 |
|---|---|---|
| Create user / Update user attribute / Move user / Delete user / Unlock user / User password changes | DN 第一段的 CN | 建立位置、修改的屬性、搬移目的地、密碼判斷 |
| Delete user child object（刪除帳號前先刪掉帳號底下的子物件） | 子物件所屬的帳號（第一個 OU 之前的 CN） | 被刪掉的子物件名稱 |
| Add member to group / Remove member from group | `member:` 的帳號 | 加入／移出哪個群組 |
| User password filter（內網、外網密碼攔截） | `change cn:` 或 `trigger by` 的帳號 | 攔截到的 hash 前 12 碼、找不到帳號（待重試） |

網域標示：外網主網域不另標，鏡像 AD（206）標「鏡像」、匯整 AD（205，`DC=fia`）標「匯整」。

鏡像的判斷方式：

- 新版檢測信的稽核紀錄有「同步目標」欄（206 的 `-mirror` 名稱，沒有時為 `-`）：有名稱的就是鏡像，標成「鏡像 pcad1」；
  同一個帳號在主 AD 與各台鏡像 AD 的紀錄分開判斷，網域名稱相同也分得開。
- 鏡像 AD 有裝密碼攔截（密碼落地）時，它的 User password filter 紀錄也帶同步目標，標成「鏡像攔截」：
  前後 5 秒內有程式寫密碼的是回寫，其餘是使用者直接在鏡像 AD 改密碼。
- 舊版檢測信沒有這一欄：沿用網域名稱含 `mirror` 或 `adfs` 的判斷。新舊信件可以混著讀。

### 密碼判斷（◆ 為注意事項）

| 判斷 | 條件 |
|---|---|
| 新增帳號後再設一次同樣的密碼 ◆新增後重設 | 目標 AD 原本的密碼時間 = 該帳號 Create user 的時間（202 新增時已帶密碼，外網攔截當下資料庫還沒有此帳號，下一輪 203 再設一次） |
| 同步密碼 | 來源（LDAP pwdlastset）比目標 AD 原本的密碼時間新 |
| 外網自改被改回 ◆被改回 | 來源比目標 AD 舊：外網直接改的密碼被 203 改回內網的密碼 |
| 外網直接改密碼 ◆外網自改 | 外網攔截到的 hash 不是程式寫入的，也不同於內網最近一次的 hash |

## 限制

- 檢測信只有「作業名稱、時間、內容」，沒有成功／失敗欄位，失敗的操作（例如 OU 搬移後帳號移動失敗）看不出來。
- 外網密碼是使用者自己改還是管理員重設，稽核紀錄分辨不出，要查外網 DC 的安全性事件（4723 使用者變更、4724 管理員重設）。
- 202 修改帳號時整組屬性 replace，只看得到寫入的值，看不出修改前的值。
- 不輸出加密密碼與 `unicodePwd`；hash 只顯示前 12 碼供比對。
