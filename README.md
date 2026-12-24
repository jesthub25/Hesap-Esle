# AccountLink (Hesap Eşle)

Minecraft hesaplarını Discord hesaplarıyla eşleyen ve LuckPerms gruplarını Discord rollerine yansıtan Spigot/Paper/Purpur eklentisi.

- **Sürüm:** 1.16.5 – 1.21.x
- **Gerekli:** [LuckPerms](https://luckperms.net) 5.4+
- **Veritabanı:** SQLite (`plugins/AccountLink/accounts.db`)

## Kurulum

1. [Discord Developer Portal](https://discord.com/developers/applications) üzerinden bot oluşturun. **Bot** sayfasında `SERVER MEMBERS INTENT` ve `MESSAGE CONTENT INTENT` seçeneklerini açın.
2. Botu sunucuya ekleyin. `Rolleri Yönet`, `Mesaj Gönder`, `Mesaj Geçmişini Oku` izinlerini verin ve botun rolünü vereceği rollerin **üstüne** taşıyın.
3. JAR'ı `plugins/` klasörüne atıp sunucuyu bir kez başlatın.
4. `config.yml` içinde `token`, `guild-id`, `channel-id` ve rol ID'lerini doldurun.
5. `/hesapesle reload` yazın. Eksik veya hatalı ayarlar konsolda belirtilir.

## Kullanım

Oyuncu oyunda `/hesapesle` yazar, aldığı kodu Discord'daki kanala gönderir. Eşlemeyi botun mesajındaki butonla kaldırabilir.

| Komut | Açıklama | Yetki |
|---|---|---|
| `/hesapesle` | Eşleme kodu verir | `accountlink.use` (herkes) |
| `/hesapesle kontrol <oyuncu>` | Eşli Discord hesabını gösterir | `accountlink.admin` (op) |
| `/hesapesle kaldir <oyuncu>` | Eşlemeyi kaldırır | `accountlink.admin` |
| `/hesapesle reload` | Ayarları yeniler, gerekirse botu yeniden bağlar | `accountlink.admin` |

Diğer adlar: `/link`, `/bagla`, `/hesapbagla`

## Rol süreleri

`duration`, rol ilk verildiğinde başlar. Süre dolunca rol alınır ve oyuncu gruptan çıkıp tekrar girene kadar geri verilmez.

Grupları LuckPerms'te zaten süreli veriyorsanız (`/lp user X parent addtemp vip 30d`) `duration: "0"` yazın. Grup bitince rol de alınır, süre uzatmaları da doğru çalışır.

## Derleme

```
mvn clean package
```

Çıktı: `target/AccountLink-<sürüm>.jar`

## 1.0'dan geçiş

JAR'ı değiştirmek yeterlidir. Veritabanı ilk açılışta otomatik yükseltilir, eski `config.yml` çalışmaya devam eder ve eksik mesajlar varsayılanlardan tamamlanır.
