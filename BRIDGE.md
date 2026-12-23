# Phoneix App Bridge (v1)

Phoneix, bilgisayar ve telefondaki **aynı uygulamanın iki yarısı** arasında (örn. PC'deki Viola ↔ telefondaki Viola) mesaj taşır.
Taşıyıcı mevcut şifreli Phoneix kanalıdır (bkz. `PROTOCOL.md`); uygulamalar kendi anahtarını, QR'ını, IP'sini, güvenlik duvarı kuralını bilmez.
Mesaj içeriği Phoneix için **opak metindir** (genelde JSON); Phoneix yorumlamaz.

```
PC uygulaması ──(127.0.0.1 yerel API)── Phoneix masaüstü ══(şifreli Phoneix kanalı)══ Phoneix Android ──(ContentProvider + yayın)── telefon uygulaması
```

## Kimlikler ve izin
- Her uygulamanın bir **uygulama kimliği** (`app`) vardır: küçük harf, rakam, `-`, en çok 24 karakter (örn. `viola`).
- **Telefonda izin:** bir uygulama ilk kez köprüyü kullanmak istediğinde Phoneix Android "`<ad>`, bilgisayarla Phoneix üzerinden konuşmak istiyor — İzin ver / Reddet" bildirimi gösterir (tek dokunuş). Karar `app` + **paket adı + imza özeti (SHA-256)** ile saklanır; sonraki çağrılar aynı pakettenmiş gibi doğrulanır. Phoneix Ayarlar'da izinli uygulamalar listelenir ve kaldırılabilir.
- **Bilgisayarda:** yerel API zaten token ile korunur (mevcut `Authorization: Bearer <token>`, dosya `~/.dynbar-ecosystem/phoneix.json`).

## Sınırlar
Tek mesaj (`data`) en çok **512 KB** (UTF-8 metin). Köprü bunu 40 KB'lık parçalara bölüp taşır. Teslim edilemeyen mesaj 2 dakika sonra düşer. İstek yanıtı için en çok 30 sn beklenir.

---

## 1) Masaüstü yerel API (PC uygulamaları için)
Taban: `http://127.0.0.1:<port>` (port ve token `phoneix.json` içinde). Hepsi `Authorization: Bearer <token>`. Yanıtlar JSON, her zaman `ok` alanı vardır.

| İstek | Gövde | Yanıt |
|---|---|---|
| `GET /bridge/status` | — | `{ok, phone:{paired, online, bridge:bool}, apps:{<app>:{allowed:true\|false\|null}}}` — `bridge`: telefondaki Phoneix köprüyü destekliyor; `allowed`: telefonda izin durumu (`null`: henüz sorulmadı/bekliyor) |
| `POST /bridge/register` | `{app, name}` | `{ok, allowed, phoneBridge}` — uygulamayı kaydeder; telefonda izin kararı yoksa telefona izin isteği yollar (bildirim). İdempotent. `phoneBridge:false` ise eski telefon uygulaması: köprü kullanılamaz |
| `POST /bridge/request` | `{app, data, timeoutMs?}` | Telefondaki uygulamaya mesaj yollar ve **yanıtını bekler**: `{ok:true, data}` ya da `{ok:false, error}` (`error`: `offline`, `denied`, `pending`, `timeout`, `nobridge`, `toolarge`) |
| `POST /bridge/send` | `{app, data}` | Yanıt beklemeden yollar (en çok 2 dk sıraya alınır): `{ok, id}` |
| `GET /bridge/poll?app=<app>&wait=<ms≤25000>` | — | Uzun yoklama: telefondaki uygulamadan gelen mesajlar: `{ok, msgs:[{id, data, reply:bool}]}`; `reply:true` ise telefon yanıt bekliyor, PC uygulaması `/bridge/reply` ile cevap verir. Mesaj bir kez teslim edilir |
| `POST /bridge/reply` | `{id, data}` | Telefondan gelen bir isteğe yanıt: `{ok}` |

Bir uygulama `poll` etmeden önce `register` etmiş olmalıdır. Kayıt, Phoneix yeniden başlayınca silinir (uygulama `register`'ı tekrarlar).

## 2) Kanal (Phoneix masaüstü ↔ Phoneix Android)
Hepsi mevcut şifreli `POST /phoneix/v1` içinde (bkz. `PROTOCOL.md`). Yeni alanlar/mesajlar:

- Telefonun `poll` mesajına: `bridge: 1` (köprü sürümü) ve `apps: [<izinli uygulama kimlikleri>]`.
- **PC → telefon:** `poll` yanıtındaki `cmds` içine yeni komut: `{type:"app", app, id, kind:"req"|"send"|"rep", ref?, seq, last, data}`; `data` base64 parça (ham ≤ 40 KB), `seq` 0'dan, `last` son parça. `kind:"rep"` bir telefon isteğine yanıttır (`ref` = telefonun istek kimliği).
  Sıradan komutlar 30 sn sonra düşer; **`app` komutları köprünün kendi kuyruğunda tutulur**: telefon `kind:"ack"` yollayana kadar her `poll`'da yeniden verilir (en çok 2 dk), sonra düşer.
- İzin isteği: `{type:"appperm", app, name}` (PC → telefon). Telefon kararı `{type:"appperm", app, allowed:bool}` mesajıyla yollar (ve `poll`'daki `apps` listesi güncellenir).
- **Telefon → PC:** `{type:"app", app, id, kind:"req"|"send"|"rep"|"ack", ref?, ids?, seq, last, data}`. `kind:"ack"`: `app` ve (yeni, rastgele) `id` taşır; `ids` = alınıp **tamamlanan tam mesajların** kimlikleri (PC'nin yolladığı `id`ler; parça değil). PC, onaylanan mesajı kuyruğundan siler. Telefon aynı kimliği iki kez görürse (onay kaybolmuştu) yeniden onaylar ama uygulamaya ikinci kez teslim etmez. Yanıt (200) `{ok:true}`.
- **İzin iptali:** telefonun `poll` mesajındaki `apps` listesinde daha önce izinli olan bir uygulama yoksa PC onu iptal edilmiş sayar (bekleyen istekleri `denied` ile bitirir).
- PC, telefonu son `poll`'dan itibaren 120 sn içinde çevrimiçi sayar.
- Telefon, parçaları sırayla gönderir; PC parçaları birleştirir (en çok 512 KB, aşarsa `{ok:false,error:"toolarge"}`).

## 3) Android (telefon uygulamaları için)
**Phoneix → uygulama (teslim):** Phoneix, mesajı kayıtlı uygulamaya **açık yayınla** teslim eder: eylem `app.phoneix.BRIDGE`, paket = uygulamanın paketi, bileşen = uygulamanın `register` sırasında bildirdiği alıcı sınıfı. Ekstralar: `app`, `id`, `kind` (`req`|`send`), `data` (String). Uygulama `req` mesajına `reply` ile yanıt verir.
**Uygulama → Phoneix:** `ContentProvider` yetkisi `app.phoneix.bridge` (dışa açık). `contentResolver.call(Uri.parse("content://app.phoneix.bridge"), method, arg, extras)`:

| method | extras | sonuç Bundle |
|---|---|---|
| `status` | `app` | `ok`, `installed:true`, `allowed:bool\|null`, `pcOnline:bool`, `bridge:1` |
| `register` | `app`, `name`, `receiver` (uygulamanın kendi paketindeki alıcı sınıf adı) | `ok`, `allowed` (`null`: izin bekleniyor; Phoneix bildirimi gösterir) |
| `request` | `app`, `data`, `timeoutMs` | bloklar; `ok`, `data` ya da `error` (`denied`, `pcoffline`, `timeout`, `toolarge`) |
| `send` | `app`, `data` | `ok`, `id` |
| `reply` | `app`, `id`, `data` | `ok` |

Phoneix, çağıranın paketini ve imzasını `Binder.getCallingUid()` ile doğrular; kayıtlı `app` kimliği başka bir pakete/imzaya aitse `ok:false,error:"denied"` döner. Telefon uygulaması `status` ile köprünün varlığını (`installed`) anlar; Phoneix yoksa ya da eskiyse çağrı başarısız olur ve uygulama kendi yedeğine (örn. Viola'da QR/LAN) düşer. `<queries>` ile `app.phoneix` görünürlüğü bildirilmelidir.

## 4) Sürüm
`bridge: 1`. Phoneix masaüstü 0.5.0, Android 0.5.0 ile birlikte gelir. Eski telefon uygulaması `bridge` alanını göndermez → `phoneBridge:false`.

## 5) Sürüm 2 (Phoneix 0.7): bağlantı bilgisi
Sürüm 1 uygulamaları değişmeden çalışır; yeni alanlar yalnızca eklenir. Telefon `poll`'unda `bridge:1` kalır, ayrıca `bv:2` gelir.

- **Masaüstü** `GET /bridge/status`: `bridgeVersion: 2` ve `link: { via, rttMs, metered }`. `via`: `lan` (yerel ağ ya da hotspot), `tailscale` (uzaktan) ya da `offline`; `rttMs`: ağ gecikmesi (-1: bilinmiyor); `metered`: bağlantı telefonun mobil verisinden sayılıyor (uygulama büyük gönderileri ertelemeyi düşünebilir).
- `POST /bridge/send` isteğine `ttlMs` (1 sn - 10 dk, varsayılan 2 dk): teslim edilemeyen iletinin ömrü. Uzak bağlantı kopabileceği için uzun süreli iletiler bunu artırabilir.
- `POST /bridge/request` `timeoutMs` sınırı yerel/hotspotta 30 sn, `tailscale` yolunda 90 sn (varsayılan 30 sn).
- **Android** ContentProvider `status` sonucu: `bridgeVersion: 2`, `via` (`lan`/`tailscale`/`offline`), `metered`, `rttMs`. Uygulama `bridgeVersion` yoksa sürüm 1 sayar.

## 6) Sürüm 3 (Phoneix 0.8): köprü dosya aktarımı (`filesend`)
Sürüm 1 ve 2 uygulamaları değişmeden çalışır; tüm yeni alanlar eklemedir. Telefon `poll`'unda `bridge:1` kalır, `bv:3` gelir.

- **Masaüstü** `GET /bridge/status`: `bridgeVersion: 3` ve `saveDir` (PC'deki dosya alma klasörünün tam yolu; örn. `<saveDir>/Viola` klasörünü kütüphaneye eklemek için).
- **Android** ContentProvider `status` sonucu: `bridgeVersion: 3`, `filesend: true`.
- **Android** ContentProvider `app.phoneix.bridge` yeni metotlar (hepsinde `app` + kayıt sırasında verilen `token` zorunludur; geçersiz/eksikse `ok:false, error:"denied"` ve paket/imza doğrulaması yapılır). Bu akışta `ShareActivity` açılmaz; aktarım ön plan servisiyle arka planda sürer ve bitince bildirim kapanır.

| method | extras | sonuç Bundle |
|---|---|---|
| `filesend` | `uris` (`ArrayList<String>`, `content://` adresleri; çağıran `grantUriPermission("app.phoneix", uri, FLAG_GRANT_READ_URI_PERMISSION)` vermiş olur), `ids` (`ArrayList<String>`, sabit 16 hex kimlik; `uris` ile aynı sırada), `names` (`ArrayList<String>`, görünen ad), `lanOnly` (`Boolean`, varsayılan `true`), `folder` (`String`, PC alt klasörü, örn. `Viola`) | `ok`, `batch` (String kimlik) ya da `error`: `denied`, `badargs`, `toomany` (en çok 500 dosya), `busy` (`pcoffline` dönmez; bekler) |
| `filestatus` | `batch` | `ok`, `state` (`running`\|`waiting`\|`done`\|`error`\|`cancelled`), `reason` (`waiting` iken `lan`\|`pc`), `total`, `done` (tamamlanan + atlanan dosya sayısı), `skipped`, `failed`, `bytesTotal`, `bytesSent`, `current` (şu an giden görünen ad), `lastError` |
| `filecancel` | `batch` | `ok` (ya da `denied`, `badargs`, `notfound`) |

- **Tek etkin batch:** Bir uygulama aynı anda en çok 1 etkin (`running` veya `waiting`) batch'e sahip olabilir; etkin batch varken yeni `filesend` çağrısı `{ok:false, error:"busy"}` döner (uygulama öncekini `filecancel` ile iptal edebilir veya bitmesini bekler).
- **Yalnızca yerel ağ (`lanOnly=true`):** Aktarım yalnızca ölçüsüz Wi-Fi veya telefonun kendi hotspot'unda (`via=lan`, `metered=false`) ilerler; Tailscale adresleri hiç denenmez ve `DataBudget.gate` (mobil veri onayı) bu akışta sorulmaz. Başka yola düşerse `waiting` (`reason:"lan"` ya da `reason:"pc"`) durumunda bekler, uygun yol gelince kaldığı parça sınırından devam eder.
- **Kalıcılık ve kaldığı yerden devam:** Batch kuyruğu (kimlikler + URI'ler) diskte saklanır; Phoneix yeniden başlasa da sürdürülür. Yeniden başlatma sonrasında bir dosyanın URI okuma izni kalmadıysa yalnızca o dosya `failed` olur ve `lastError:"uri"` yazılır; kalan dosyalar devam eder.
- **Kanal (`putstat` + `put`):** Telefon her dosya öncesi `{type:"putstat", id, name, size, folder}` sorar; PC `{ok:true, have, exists}` döner. `exists:true` (aynı ad + aynı boyut tam dosya var) ise telefon atlar (`skipped`). Aksi halde `have` (1 MiB parça sınırına hizalı bayt) konumundan `seq = have / 1 MiB` ile `put` parçalarını sürdürür; PC beklediği `seq` ile uyuşmayanı `{ok:false, error:"seq", expect:n}` ile reddeder ve telefon `putstat` ile yeniden hizalar. `folder` yalnızca `[A-Za-z0-9 _.-]` ve en çok 40 karakterdir (`..` veya `/`, `\` içeren değerler yok sayılır).
