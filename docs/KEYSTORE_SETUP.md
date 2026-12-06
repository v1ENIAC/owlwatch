# OwlWatch Android Release Keystore Kurulum Rehberi (Windows PowerShell)

Bu rehber, OwlWatch release APK'larını APK Signature Scheme v2 + v3 ile imzalamak için **30 yıllık (10.950 gün) RSA-4096 PKCS12 (`.p12`)** keystore oluşturma ve Private GitHub deposuna 4 gizli anahtar (Secret) olarak ekleme adımlarını kapsar.

> **Güvenlik Uyarısı:** `.p12` dosyasını ve parolaları **asla** Git deposuna commit etmeyin. Keystore kaybedilirse mevcut kurulu cihazlara OTA güncelleme yapılamaz; dosyanın şifreli çevrimdışı yedeğini (ör. KeePassXC / Bitwarden / şifreli USB) saklayın.

---

## Önkoşul

JDK 17 kurulu olmalı ve `keytool` komutu `PATH` içinde erişilebilir olmalıdır:

```powershell
keytool -version
```

---

## 1. 30 Yıllık RSA-4096 PKCS12 Keystore Oluşturma

PowerShell'de güvenli, depo dışındaki geçici bir klasöre geçin (ör. `C:\Keys\owlwatch`) ve aşağıdaki komutu çalıştırın:

```powershell
New-Item -ItemType Directory -Force -Path "$env:USERPROFILE\owlwatch-keys" | Out-Null
Set-Location "$env:USERPROFILE\owlwatch-keys"

keytool -genkeypair -v `
  -storetype PKCS12 `
  -keystore owlwatch-release.p12 `
  -alias owlwatch-release `
  -keyalg RSA `
  -keysize 4096 `
  -sigalg SHA256withRSA `
  -validity 10950 `
  -dname "CN=OwlWatch Release, OU=Security, O=ProjectTieneDiagAdv, L=Izmir, S=Izmir, C=TR"
```

Komut sizden güçlü bir **Keystore parolası** (en az 24 karakter, rastgele) ve aynı veya ayrı bir **Key parolası** isteyecektir. PKCS12 formatında her ikisini aynı güçlü parola olarak belirlemek önerilir.

### Sertifika Parmak İzini (SHA-256) Doğrulama ve Kaydetme

```powershell
keytool -list -v -keystore owlwatch-release.p12 -storetype PKCS12 -alias owlwatch-release
```

Çıktıdaki `SHA256:` parmak izini güvenli bir yerde saklayın; OTA güncelleme doğrulamalarında referans olarak kullanılır.

---

## 2. Keystore Dosyasını Base64'e Çevirme

`.p12` dosyasını satır sonu olmadan tek satırlık Base64 metnine dönüştürüp doğrudan panoya kopyalayın:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("owlwatch-release.p12")) | Set-Clipboard
```

> Base64 metnini geçici bir `.txt` dosyasına yazmaktan kaçının. İşiniz bitince panoyu temizlemek için `Set-Clipboard -Value ""` komutunu çalıştırın.

---

## 3. Private GitHub Reposuna 4 Secret Ekleme

GitHub üzerinde Private deponuza gidin:
**Settings → Secrets and variables → Actions → New repository secret**

Aşağıdaki 4 Secret'ı birebir aynı adlarla oluşturun:

| Secret Adı | Değer |
| :--- | :--- |
| `OWLWATCH_KEYSTORE_BASE64` | 2. adımda panoya kopyalanan tek satırlık Base64 string |
| `OWLWATCH_KEYSTORE_PASSWORD` | 1. adımda belirlenen Keystore parolası |
| `OWLWATCH_KEY_ALIAS` | `owlwatch-release` (1. adımda `-alias` ile verilen ad) |
| `OWLWATCH_KEY_PASSWORD` | 1. adımda belirlenen Key parolası |

---

## 4. Yayın (Release) Tetikleme ve Temizlik

1. Panoyu temizleyin:
   ```powershell
   Set-Clipboard -Value ""
   ```
2. `owlwatch-release.p12` dosyasını şifreli parola yöneticinize / çevrimdışı yedeğinize kaydedin.
3. İlk imzalı APK'yı üretmek için yeni bir sürüm etiketi gönderin veya GitHub Actions üzerinden **Release Signed APK → Run workflow** adımını tetikleyin:
   ```powershell
   git tag v1.0.0
   git push origin v1.0.0
   ```

Workflow, APK'yı derleyip imzalar, `apksigner` ile **v2 + v3** imzasını doğrular, `SHA256SUMS.txt` ve `release-manifest.json` dosyalarını üretir, geçici keystore'u güvenli biçimde (`shred -u`) siler ve Private GitHub Release olarak yayınlar.
