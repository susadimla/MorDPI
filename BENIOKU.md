# MorDPI

Erişim engeli olan siteleri açan, tamamen kendi cihazında çalışan küçük bir program. Windows ve Android sürümü var.

## Windows

1. `windows\MorDPI.exe` dosyasına çift tıkla. Kurulum ve yönetici izni gerekmez.
2. Ortadaki düğmeye bas. Kapatmak için tekrar bas.
3. Discord açıksa tamamen kapatıp yeniden aç.

Açıkken küçültürsen saatin yanına iner. Pencereyi çarpıdan kapatırsan program durur ve Windows'un proxy ayarı eski hâline döner.

## Android

Android 10 ve üstünde çalışır.

1. `android\MorDPI.apk` dosyasını telefona kopyala ve dokunup kur. Android "bilinmeyen kaynak" izni isterse ver.
2. Uygulamayı aç, ortadaki düğmeye bas ve ilk seferde VPN iznini onayla.
3. Kapatmak için düğmeye tekrar bas ya da bildirimdeki **Kapat**'ı kullan.

- **Tek dokunuş:** Hızlı ayarlar panelini düzenleyip MorDPI düğmesini eklersen uygulamayı açman gerekmez.
- **Kapsam dışı uygulamalar:** VPN açıkken çalışmayan banka uygulamalarını ve gecikmeye duyarlı oyunları buradan işaretle. Bunlar MorDPI'yi atlayıp doğrudan bağlanır.
- **Arka planda kapanıyorsa:** Telefonun pil ayarlarından MorDPI için kısıtlamayı kaldır.

## Nasıl çalışır

- Windows'ta proxy ayarını `127.0.0.1:18018` yapar. Android'de telefonun içinde biten yerel bir VPN kurar. İkisinde de trafik aradaki başka bir sunucuya gitmez.
- Site adreslerini Google'ın şifreli DNS'inden sorar, yanıt gecikirse Cloudflare'i de dener.
- Her siteye önce normal bağlanır. Yanıt gelmezse yalnızca ilk paketi farklı biçimde gönderir ve o sitede neyin çalıştığını hatırlar. Sonraki veriye dokunmaz.

## Sınırları

- IP adresini gizlemez, IP'si tümden engellenmiş siteleri açamaz.
- Windows sürümü, proxy ayarını kullanmayan programları ve UDP trafiğini (oyunlar, Discord ses) kapsamaz. Android sürümü UDP'yi de taşır.
- Başka bir VPN ile aynı anda kullanılamaz.
- Android sürümü açıkken uygulamalar yalnızca IPv4 kullanır.

## Kaynaktan derleme

- **Windows:** `windows\derle.bat`. Windows'un içindeki derleyiciyi kullanır.
- **Android:** `android\derle.bat`. Android SDK (platform 36 ve build-tools) ile JDK 17 veya üstü gerekir.

`android\mordpi.keystore` uygulamanın imza anahtarıdır. Yeni sürümü eskisinin üstüne kurabilmek için aynı dosya gerekir; sakla ve paylaşma.
