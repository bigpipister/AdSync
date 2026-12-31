# AdSync / cht-directory-connector

內網 AD 的帳號、群組、OU、密碼，經實體隔離的中介，同步到外網 AD 的系統。
本檔記錄系統全貌、歷史由來、2026-12-30 討論後的設計決策，以及部署時的新開關。

## 1. 專案組成

| 目錄 | 內容 |
|---|---|
| `cht-directory-connector/cht-activedirectory-sync-connector` | 主程式，一次性批次，由 Jenkins 以 `-name ADWSxxxX` 執行 |
| `cht-directory-connector/cht-directory-connector-common` | 共用：LDAP 操作、entity、repository、稽核／狀態／事件紀錄 |
| `cht-directory-connector/cht-activedirectory-intercept-service` | 密碼攔截服務（裝在 DC 上，聽 `127.0.0.1:3888/adws`），內含查詢網頁 |
| `adpwdfilter` | AD password filter DLL，把帳密 POST 給攔截服務 |
| `adpwdweb` | 攔截服務網頁的前端原始碼（編譯後放進攔截服務的 static） |
| `idm/jenkins/jobs/<區>/{內網,中介,外網}` | 各區 Jenkins job 設定（repo 內大多是停用狀態的匯出檔） |
| `idm/testenv` | docker compose 測試環境（Samba 模擬 AD），實際跑在另一台測試主機 |
| `idm/tools/audit-msg` | 把檢測信的稽核紀錄依員編整理的工具（正式維運用，不是測試環境） |
| `idm-doc` | 維運文件、簡報、交付文件 |

區局代碼：A05、B01、D01、E01、H01、FIA（另有 Dev、Test）。

## 2. 歷史由來

- **YBD** 是上游建立組織與人員的系統。同步的資料稱為 MOF，就是使用者資料。
- 舊架構：YBD 寫入 Novell，本專案掃描 Novell 到 metaverse 開頭的表（使用者口語稱 material_），
  內、外網 AD 的掃描結果都跟那些表比對後寫回 AD。
- 新架構：新 YBD 直接寫內網 AD，metaverse 表移除。**內網 AD 是唯一權威，外網 AD 是它的投影。**
- 因此程式裡有許多歷史遺留，**不要當成 bug 修**：
  202／203 只有 `placeholder == EXTERNAL` 的分支、註解掉的 Metaverse／Exchange／eDirectory 程式、
  參數名 `ldapPwdlastsetTime`、稽核明細的 `LDAP pwdlastset`、掃描時跳過 `_YBDTEMP`、
  `PlaceHolder.BRIDGE`、`從舊IDM同步密碼到新IDM` job、未使用的 `fia_details` 表。
- `modifyOrganizationPerson` 只在 `sn` 有值時才寫 `sAMAccountName`：既定行為（sn 通常等於 sAMAccountName）。
- 各單位的 PC 也加入內、外網 AD 的網域，PC 登入用的就是 MOF 帳密。

## 3. 現行資料流

```
內網 AD ──201 掃描──▶ 內網 DB  details(placeholder=inner)
   │ 密碼：DC 上的 DLL → 攔截服務 → 加密後寫進 details.unicodepwd / unicodepwd_hash / pwdlastset
   ▼ 中介 job：內網 DB → 中介 DB → 外網 DB（details → sync_details）
外網 DB ──201 -dotrans──▶ external_details（換成外網 domain / UPN，套外網規則）
   │ 同時掃外網 AD → details(placeholder=external)
   ▼ 202 比對 external_details 與 details(external) → 新增／搬移／修改外網 AD
   ▼ 203 密碼 hash 不同 → 解密後改外網 AD 密碼並解鎖
   ▼ 204 內網已標記刪除且外網已是 514/DELETE → 刪外網 AD 帳號
回程：外網 DB → 中介 DB → 內網 DB（外網 details → sync_details，加 status / event / audit logs）
```

### Job 代號

| 代號 | 作用 |
|---|---|
| ADWS201X | 掃描 AD 進 `details`；外網加 `-dotrans` 產生 `external_details` |
| ADWS202X | 同步 OU／群組／帳號到外網 AD（只在外網有作用） |
| ADWS203X | 密碼：外網把內網密碼寫進外網 AD；內網帶 `-mirror` 時回寫主 AD（新） |
| ADWS204X | 清除：內網標記 `-1`，外網刪 DB 與 AD |
| ADWS205X | 匯整：帳號同步到另一台匯整 AD（FIA 用，來源可選 details / external_details） |
| ADWS206X | 鏡像：把目前 placeholder 的 `details` 照抄到另一台 AD |
| ADWS901X / 902X | memberOf 校正 |

### 資料表重點

- 主鍵：帳號、群組是 `cn + placeholder`，OU 是 `ou + placeholder`。
- `objectguid = -1`：已刪除標記；`-2`：排除清單（`excludepersonfile`）。
- `details`（placeholder=external）是外網主 AD 的**現況**；`external_details` 是外網主 AD **應該長怎樣**。
- 外網 `details` 的刪除是整列刪掉；`external_details` 則保留 `-1` 的列。
- `status_logs` 主鍵 `(region, jobname, dn)`，`event_logs` 主鍵 `(region, jobname, dn, exceptionhash)`。

### 中介

`idm/jenkins/jobs/<區>/中介` 四個 job，都是 `\COPY` 匯出 CSV → staging 表 → `INSERT ... ON CONFLICT DO UPDATE`。

- **只做 upsert，不傳遞刪除**，所以刪除靠 `-1` 標記。匯出失敗最壞是這一輪沒更新，不會誤刪。
- 四個 job 各自 `H/3` 計時，沒有上下游關係（README 寫的每五分鐘串接與實際不同）。
- repo 內的版本沒有 keepalive／timeout／連線預檢，也沒有 `set -e`；`idm-doc/維運文件/中介log異常處理方式.txt` 有修正做法。
- **新增任何資料表前先想：它會不會被中介搬走。** `details` 整張會被搬到外網，
  外網 201 會把搬過去的每一列都轉成 `external_details`。

## 4. 2026-12-30 的需求與決策

### 背景

甲方可能在內網、外網各再建一套 AD，專門給 PC 加網域用，要與 YBD 的 AD 切開。
原因：YBD 的 AD 是稅務系統 SSO 的帳密來源，登入失敗會鎖帳號，不想讓 PC 登入失敗鎖到 SSO。
新 AD **不加入原 AD 站台、沒有信任關係**，有自己一份帳密，由本程式同步。需求尚未最終確認。

### 關鍵認知

- 密碼改到哪一台 AD，取決於使用者用哪個網域的帳號登入。PC 加入新 AD 後，在 PC 上改密碼會改到**新 AD**。
- **外網 PC 不會改密碼，只有內網能改。** 所以外網不管幾台新 AD，都用 206 單向鏡像即可。
- 內網新 AD 是密碼的來源之一，所以內網需要雙向處理。

### 決策一：206 支援多台鏡像

- 設定只有 `activedirectory.service.mirrors.<名稱>`，**沒有單一的 `mirror` 區塊**（使用者認為並存是多餘的）。
- `-mirror <名稱>` 必填，一個 job 同步一台。名稱限小寫英數字與 `-`，最長 32，大寫會自動轉小寫。
- 設定用 `Binder` 在執行 206 時才讀取，**不是啟動時綁定的 bean**。
  原因：`mirrors:` 留空會讓 `@ConfigurationProperties` 綁定失敗，所有 job 都啟動不了（實測過）。
  延續既有原則：205／206 的設定與連線只在該 job 執行時才生效，不影響其他 job。
- 各台以鏡像名稱區分：
  - `status_logs` / `event_logs` 的 jobname：`mirror-<名稱>`，中文名稱 `鏡像AD同步(<名稱>)`
  - `audit_logs.correlationid`：`<名稱>`（主 AD、205 的紀錄維持空值）

### 決策二：內網新 AD 的密碼採「落地、比 hash」

曾考慮「新舊 AD 的攔截都寫進同一列 `details`」，否決。原因：資料庫分不出密碼是誰改的，
只能用 AD 的密碼變更時間猜哪一台落後；程式寫入又會觸發攔截更新時間，造成每輪重寫的迴圈，
還得改已上線 DC 的攔截服務。

採用的做法：**各記各的**。

- `details` 的密碼 = 主 AD（舊 AD）目前的密碼，只有主 AD 的攔截會寫。
- 新表 `connector_space_ad_person_mirror_pwd` = 鏡像 AD 目前的密碼，只有鏡像 AD 的攔截會寫。
- 每輪對每個帳號比對：

  ```
  hash 相同                 → 不做事
  不同，details 較新        → 206 把密碼寫進鏡像 AD
  不同，小表較新            → 203 -mirror 把密碼回寫主 AD
  ```

- 程式寫入後，被寫入那台的攔截會把自己那份紀錄更新成同一組密碼，兩邊 hash 相同即停止。
- `details` 更新後，往外網的流程照舊，外網與中介都不用改。
- 這張表**必須是獨立的表**，不可放進 `details` 用別的 placeholder 區分（會被中介搬到外網弄亂基準）。
  它只存在內網 IDM DB，不經中介。
- 額外保護：206 與 203 回寫除了比 hash，還會看 AD 本身的 `pwdLastSet`，AD 已較新就不寫。
  避免某一邊攔截服務異常時每輪重寫。
- **這是「程式不改內網 AD」的唯一例外。** 原則上內網主 AD 只由 YBD 寫入，本程式在內網只讀取；
  內網 203 帶 `-mirror` 的回寫是唯一會寫內網主 AD 的地方，而且只寫密碼與解鎖，其他屬性、OU、群組一律不寫。
  第 2 節的「內網 AD 是唯一權威」對密碼已不成立：密碼來源有內網主 AD 與內網新 AD 兩個，較新的為準。
  回寫的稽核紀錄作業名稱為 `pwd-<名稱>`，查主 AD 的密碼或鎖定狀態異動時要多看這個來源。
- 205 當初否決記 hash 的理由（目標 AD 密碼不會被手動改）對外網鏡像仍成立，所以外網維持不落地、比時間。

### 密碼同步規則總表

| 位置 | job | 條件 | 動作 |
|---|---|---|---|
| 外網主 AD | 203 | hash 不同 | 用內網的密碼覆寫，不比時間（內網為準） |
| 外網鏡像 AD | 206 | `details` 的時間比鏡像 AD 上的密碼時間新 | 寫進鏡像 AD（沒有小表，只比時間） |
| 內網新 AD | 206 | hash 不同，而且 `details` 較新 | 寫進新 AD |
| 內網新 AD | 203 `-mirror` | hash 不同，而且小表較新 | 回寫舊 AD |

- 外網主 AD 的「目標密碼」記在外網 `details`（外網攔截寫回），角色等同小表；203 拿它和 `external_details`（內網帶來的）比。
- 外網鏡像 AD 沒裝攔截、沒有小表。有人直接在上面改密碼的話，鏡像的時間較新，206 不會蓋回去，
  要等來源下次改密碼才修正；所以要請甲方在外網鏡像 AD 擋掉變更密碼。
- 內網兩條另有保護條件：要寫入的那台 AD 本身的 `pwdLastSet` 不能已經比要寫的密碼新，
  避免攔截服務異常時每輪重寫。正常情況不影響結果。
- 兩種判斷方式的名稱（討論時使用）：
  - **來源為準**：兩邊不同就用來源覆寫，不比時間。只有一邊能改密碼時用（外網主 AD 的 203）。
  - **較新的為準**：兩邊不同再比時間。兩邊都能改密碼時用（內網新 AD）。
- 曾討論讓外網鏡像也裝攔截、建小表，206 改成「來源為準」（hash 不同就覆寫）。**尚未實作**：
  需要在 206 的密碼判斷加一個模式；現有的 `pwd-landed` 是「較新的為準」，直接用在外網會因為沒有回寫而不一致。
  代價是每台外網鏡像 DC 都要裝攔截，且攔截異常時會每輪重寫。

### 決策三：檢測信與稽核整理工具

- 異動統計依「網域 + 同步目標」分組，補上群組與 OU 的刪除數。
- 稽核紀錄多一欄「同步目標」（空值顯示 `-`，因為 bash 以 tab 讀欄位時空欄會被吃掉）。
- `audit_by_account.py` 以同步目標欄判斷鏡像；舊版信件沿用網域名稱含 `mirror`／`adfs` 的判斷。

## 5. 部署時的開關

### 三個開關各自管什麼

| 開關 | 設在哪 | 誰看 | 作用 |
|---|---|---|---|
| `-Dserver.mirrorName=<名稱>` | 新 AD 的攔截服務 | 攔截服務 | 密碼寫小表，不寫 `details` |
| `mirrors.<名稱>.pwd-landed: true` | 內網 yml | **只有 206** | 206 的密碼判斷多比一次小表 |
| `-mirror <名稱>` | job 參數 | 206 和 203 | 指定是哪一台鏡像 |

小表 = `connector_space_ad_person_mirror_pwd`。

### 206 怎麼知道要比小表

靠的就是 yml 裡的 `pwd-landed`。`-mirror <名稱>` 對 206 有兩個用途：

1. 到 yml 找 `mirrors.<名稱>` 那一組設定（連線、網域，以及 `pwd-landed`）。
2. `pwd-landed` 是 `true` 時，用這個名稱到小表撈出屬於這台鏡像的資料列來比對。

所以同樣是 `-name ADWS206X -mirror <名稱>`，行為由 yml 決定：

- 外網的鏡像設 `pwd-landed: false`：不碰小表，只比時間。
- 內網的新 AD 設 `pwd-landed: true`：多比小表的 hash。

### 203 怎麼知道要回寫

203 不讀 `mirrors.<名稱>` 那組設定，它的開關就是 `-mirror` 參數本身：

- 內網有帶 `-mirror <名稱>`：用這個名稱到小表撈資料，和 `details` 比 hash，小表較新的就寫回舊 AD。
- 內網沒帶：和現在一樣什麼都不做。
- 外網：不管有沒有帶，都走原本的外網密碼同步。

回寫是寫進主 AD，用的是 yml 裡原本的主 AD 連線，所以不需要鏡像那組連線設定。

### 為什麼不會來回互寫

比對的第一步是 hash，**hash 相同就結束，不看時間**；時間只在 hash 不同時用來決定哪一邊是新的。

```
1. hash 相同？            → 是：結束，什麼都不做
2. hash 不同，誰的時間新？ → details 新：206 寫進新 AD
                           → 小表新：203 回寫舊 AD
```

| 步驟 | 發生什麼 | `details` | 小表 | 比對結果 |
|---|---|---|---|---|
| 1 | 使用者在 PC 改成 B | A，09:00 | B，10:00 | hash 不同，小表較新 → 203 回寫 |
| 2 | 203 把 B 寫進舊 AD，舊 AD 攔截更新 `details` | B，10:05 | B，10:00 | |
| 3 | 206 來比 | B，10:05 | B，10:00 | hash 相同 → 不做事 |

第 3 步 `details` 的時間雖然比小表新，但兩邊是同一組密碼，206 不會寫，新 AD 的攔截也不會被觸發。
只比時間的話就會來回互寫，因為每次攔截都把時間更新成當下。

### 整理成一句話

- **攔截**：`mirrorName` 決定密碼寫哪張表。
- **206**：`-mirror` 指定哪一台，yml 的 `pwd-landed` 決定要不要比小表。
- **203**：內網帶了 `-mirror` 就回寫，名稱用來找小表的資料。

三個地方的名稱要相同，因為小表是用這個名稱區分各台鏡像的。
名稱限小寫英數字與 `-`，最長 32；攔截服務與 job 參數帶大寫時都會自動轉小寫。

### yml 範例（`application.yml` 或各區 yml）

```yaml
activedirectory:
  service:
    mirrors:
      pcad1:                    # 鏡像名稱，自訂
        enabled: true
        domaindn: "DC=...,DC=gov,DC=tw"
        mofdn:                  # 留空則由主 AD 的 mofdn 換 domain
        upndomain: "@..."
        pwd-buffer-minutes: 0
        pwd-landed: false       # 鏡像 AD 的密碼是否落地，只有 206 會讀
        ldap:
          host:                 # 可多台，逗號分隔，排前面的優先
          port: 636
          secure: true
          username:
          password:
```

### 其他相關設定

| 設定／參數 | 說明 |
|---|---|
| `mirrors.<名稱>` | 一組一台鏡像 AD。MOF 根 OU 要先在鏡像 AD 手動建好 |
| `removeuser.enabled` / `maxlimit` | 204 與所有鏡像共用，各類物件分開計算 |
| `-Dserver.logRegion=inner\|external` | 攔截服務的場域，鏡像模式下仍要設（用來確認帳號存在於 `details`） |
| `-Dlog.datasource.*` | 攔截服務寫入用連線（`details` 密碼、小表、稽核） |
| `-Dweb.datasource.*` | 攔截服務網頁查詢用連線，本次未改動 |

- 攔截服務的參數寫在 WinSW 設定檔的 `<arguments>`，以 `-D` 傳入。
- 鏡像模式下，`details` 沒有的帳號不會寫進小表（避免存到管理員、服務帳號的密碼）。
- LDAP 連線（主 AD、205、206）的 `host` 都可填多個 IP：依序嘗試、不輪流，第一台連不上才換下一台；
  所有 IP 共用同一個 port。攔截服務連的是資料庫，只能設一個位址。

## 6. 上線步驟

### 外網：新增鏡像 AD（純 206）

1. 鏡像 AD 建好 MOF 根 OU 與同步用帳號。
2. 外網 yml 加 `mirrors.<名稱>`，`pwd-landed: false`。
3. 新增 Jenkins job：`-name ADWS206X -mirror <名稱> -basedn <MOF>`，串在 204 之後；多台時依序跑，不要同時。
4. 第一次先帶 `-dryrun true` 看 log。
5. 請甲方在外網新 AD 用 GPO 擋掉變更密碼、密碼設為不過期或比內網長，避免外網 PC 改了密碼造成不一致。

### 內網：新增 PC 用的新 AD（206 + 落地 + 回寫）

1. 內網 IDM DB 建 `connector_space_ad_person_mirror_pwd`
   （`production/sql/idm_in.ddl` 最後一段，或 `db/sql/004-mirror_pwd.sql`）。
2. 新 AD 的**每一台** DC 裝 DLL 與新版攔截服務，啟動參數加 `-Dserver.mirrorName=<名稱>`，
   並使用與舊 AD 相同的 `adws.jceks`（否則回寫時解不開密碼）。
3. 內網 yml 加 `mirrors.<名稱>`，`pwd-landed: true`。
4. 新增兩個內網 Jenkins job：
   - `-name ADWS206X -mirror <名稱> -basedn <MOF>`
   - `-name ADWS203X -mirror <名稱> -basedn <MOF>`
5. 舊 AD 的 DC 不用動。
6. 兩台 AD 的密碼原則要一致，否則一邊收下的密碼另一邊寫不進去。
7. 確認內網 yml 連主 AD 的同步帳號，在主 AD 的 MOF 範圍有**重設密碼與解鎖（寫入 lockoutTime）**的權限。
   以前內網只讀取，這個帳號可能只有讀取權限；沒有開的話回寫會失敗（正式環境的現況尚未查過）。

### 檢測信

八個區的「系統檢測」job 設定在 repo 內已更新，正式環境各區的 Jenkins 要另外套用。

## 7. 已知行為與限制

- 鏡像比主 AD 晚一輪：新帳號、密碼、刪除都要等主 AD 被下一輪 201 掃進 `details`。
- 空的鏡像 AD 跑一次 206 就能建出 OU、群組、帳號與成員關係，但：
  - `details` 沒有密碼的帳號不會建（密碼只來自攔截或舊 IDM 搬移）。
  - 201 各根 OU 分開掃，跨根 OU 的 `memberOf` 在來源就沒有。
  - 只處理萬用／全域／網域本機三種安全性群組；`excludegroupfile` 的群組不塞成員。
  - 只帶白名單屬性；GPO 連結、委派、電腦物件不同步。
  - 帳號逐筆新增，第一輪很慢。
- 206 與 203 寫完密碼都會解鎖帳號。內網回寫照做，代表在 PC 改密碼會解開 SSO 的鎖定（待甲方確認）。
- 檢測信事件紀錄只列最新 50 筆。
- **206 排在 203 之後的原因**：206 的來源是 `details`，屬性只在 201 掃描時更新，但密碼是 203 一寫入外網 AD、
  外網攔截就即時更新。排在 203 之後，同一輪就能拿到 203 剛寫的密碼，新帳號也少晚一輪；
  有人在外網主 AD 自己改密碼時，206 讀到的已是 203 改回後的狀態，鏡像不會先改成那組密碼再改回來。
  屬性仍然晚一輪（要等下一次 201）；想同一輪到位，要在 206 之前再掃一次外網（端到端測試就是這樣做）。
- **外網新增帳號後，下一輪 203 會再設一次同樣的密碼**（正式環境每個新帳號都會發生，不是異常）：
  202 新增帳號時已帶密碼，外網攔截當下在 `details` 找不到這個帳號（`cn not found in db`），密碼進 h2 等重試；
  重試每 10 分鐘一次，趕不上下一輪 203，所以 203 看到外網 `details` 的 hash 是空的，就再寫一次。
  影響：稽核多一筆密碼變更與解鎖，外網主 AD 的密碼筆數會比鏡像多；206 沒有 hash 不建帳號，所以新帳號到鏡像再晚一輪。
  使用者已決定維持現狀、不要求密碼筆數一致。曾討論的修法（202 新增成功後直接把 hash 寫進外網 `details`）未採用。
  `audit_by_account.py` 會把這種情況標成「新增後重設」。
- 有人直接在外網主 AD 改密碼，203 會在下一輪改回內網的密碼（203 只比 hash，不比哪邊新）。
- **刪除帳號遇到子物件會失敗**（2026-12-23 正式環境外網，`CN=N108079`）：帳號底下還有子物件時，
  AD 回 `resultCode=66 (not allowed on non-leaf)`，204 刪不掉，DB 那筆也不會刪，之後每輪重試、每輪記一筆事件。
  帳號已是 514/DELETE，停用狀態不受影響。子物件是什麼尚未查出（常見的是 Exchange ActiveSync 裝置容器；
  依預設 schema 不會是電腦或聯絡人）。當時是請 AD 負責人手動刪。
  **2026-12-31 改由程式處理**（已在測試主機驗證：帳號底下建兩層子物件後刪除，204／205／206 三台都刪乾淨，
  稽核各為 2 筆 `Delete user child object` 加 1 筆 `Delete user`，無失敗紀錄；測試環境是 Samba，子物件類別為 `nTFRSSubscriptions`）：
  - 原則（使用者決定）：MOF 只由 YBD 與同步程式管理，使用者不應在帳號底下手動建物件；
    來源的帳號不在了，202／205／206 的所有目標都要刪乾淨，不能殘留。新 AD 的 MOF 也只給程式同步，會向新團隊說明不能手動更動。
  - 做法：`removeOrganizationPerson` 刪帳號前先搜尋底下所有子物件，由深到淺逐一刪除，再刪帳號。
    沒有白名單、沒有開關，204／205／206 行為一致；刪除本來就受 `removeuser.enabled` 與上限控管。
  - 每個子物件一筆稽核，作業名稱 `Delete user child object`（不是 `Delete user`，檢測信統計不會把它算成刪除帳號）；
    子物件的 objectClass 只記在 job 的 log。`audit_by_account.py` 會把它歸到所屬帳號。
  - 同步帳號在 MOF 範圍要有刪除子物件的權限，沒有的話一樣失敗並記事件。
  - **OU 不比照辦理**：OU 底下還有非同步的物件（例如有人把電腦放進 MOF）時，206 刪 OU 仍會得到 66 並記事件，
    這是刻意的，用來讓違反「MOF 不能手動更動」的情況在檢測信上看得到，程式不會去刪那些物件。
- 帳號的搜尋條件是 `objectClass=organizationalPerson`，聯絡人與電腦也符合（類別繼承），所以另外排除 `contact` 與 `computer`。
  排除 `computer` 是 2026-12-31 加的：避免 PC 用的新 AD 把電腦放在 MOF 底下時，被 206 當成多出來的帳號刪掉。
  已在測試主機驗證：內網、外網、鏡像的 MOF 底下各放一台電腦，跑三輪後都還在，資料庫裡也沒有它（舊條件三台都會找到）。
  上線前要先確認各區內、外網 MOF 底下現在沒有電腦物件（`Get-ADComputer -SearchBase <MOF> -Filter *`），
  有的話它們已經在 `details` 裡，加上排除後會被 201 判成已刪除，要先處理。
- `audit_by_account.py` 讀的是 Outlook 轉出的純文字，新增「同步目標」欄後的實際格式尚未用真信驗證。

## 8. 驗證狀態（截至 2026-12-30）

已驗證：

- sync-connector、intercept-service 以 Maven + JDK 21 編譯通過。
- `mirrors` 設定讀取（含 key 大小寫、留空、名稱不存在）。
- 檢測信腳本在 PostgreSQL 16 以假資料跑過。
- 攔截服務主模式／鏡像模式各自寫入正確的表、小表 upsert、未知帳號不寫入。
- hash 比對規則的八種情況。

**尚未驗證**：206 與 203 對真的 AD 寫密碼、端到端流程。

測試環境已補上對應的端到端情境（`E2E_PC=1 tools/e2e/e2e.sh`，見 `idm/testenv/README.md`）：
內網多一台 `samba-pc`、`ldap-proxy-in`、鏡像模式的 `interceptor-pc`，情境為 `pc-*`。
這些情境只做過語法檢查、compose 設定檢查與代理的編譯測試，**還沒有在測試主機上實際跑過**；
預設不啟用（不帶 `E2E_PC=1` 時原有的端到端測試不受影響）。

## 9. 待決事項

- 甲方最終需求（新 AD 的範圍、是否真的不建信任）。
- 內網回寫時是否解鎖主 AD 帳號。
- 是否為每台鏡像設定獨立的刪除開關與上限。
- 在測試主機上實際跑一次 `E2E_PC=1 tools/e2e/e2e.sh`，依結果修正情境或程式。
- 攔截服務網頁是否加「新舊 AD 密碼差異」查詢（目前只比內網與外網）。

## 10. 工作慣例

- commit／push 直接進 `main`，不另開分支；只在使用者要求時才 commit。
- 編譯環境依機器而定，動手前先確認（`mvn -v`、有沒有 JDK 21）：
  - 使用者的 Windows 開發機：有 Maven 3.8.8 與 JDK 21（`C:\Program Files\Eclipse Adoptium\jdk-21.0.9.10-hotspot`），
    但系統預設是 JDK 11，編譯前要把 `JAVA_HOME` 指到 JDK 21，再 `mvn clean package`，用預設的 settings.xml 即可。
    這台也能以 SSH 連到測試主機，可以直接跑端到端測試（連線資訊與密碼不寫進 repo）。
  - 沒有 Maven 與 JDK 21 的環境：編譯用 Docker，
    `maven:3.9-eclipse-temurin-21`，先把 `lib/` 裡的 `cht-kms-client-1.1.0.jar`、
    `exchange-service-client-1.0.0.jar` 以**自寫的最小 pom**（`-DpomFile`）裝進本機倉庫
    （jar 內附的 pom 參照了不存在的 parent），再 `mvn -pl <模組> -am -DskipTests package`。
    在暫存目錄的原始碼副本上編譯，不要在 repo 內產生 `target/`。
- 原始碼多為 CRLF。用腳本批次修改時要保留換行格式。
- Jenkins job 的腳本在 `config.xml` 內是 XML 跳脫過的；同名 job 八個區內容相同，要一起改。
- 測試環境在另一台主機。連不到的環境只能做編譯、單元層級與資料庫層級的驗證；
  連得到的環境（上述開發機）要實際跑端到端測試，不要只停在編譯。
