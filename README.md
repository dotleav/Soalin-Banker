# Soalin Banker

Aplikasi Android (Kotlin + Jetpack Compose) untuk mengelola bank paket soal di
[dotleav/Soalin-Bank](https://github.com/dotleav/Soalin-Bank). Setiap aksi langsung
di-commit dan di-push ke branch (default `main`) lewat GitHub API.

## Fitur

Mengikuti `scripts/manage.js` dan GUI `bank-gui.ps1`:

- Lihat semua paket, dikelompokkan per kategori, dengan pencarian.
- Ganti nama paket, pindah kategori, pindah tier (reguler / premium), dan hapus paket
  beserta gambarnya.
- Ganti nama kategori, bisa dibatasi ke satu tier.
- **Tambah paket dari .docx** (tombol Tambah): pilih file, isi nama, kategori, dan tier,
  lalu kirim. App meng-upload file ke `inbox/` di repo. Workflow
  `.github/workflows/add-package.yml` lalu menjalankan `scripts/add-package.js` dan
  menulis hasilnya ke `packages/` dan `index.json`. Paket baru muncul setelah beberapa menit.
  Job yang gagal dipindah ke `inbox/failed/`, alasannya ada di tab Actions.

Setiap aksi menjadi satu commit berisi semua file yang berubah:
`index.json`, `packages/<id>.json`, dan gambar yang dihapus.


## Setup

1. Buka folder ini di Android Studio (Ladybug atau lebih baru), lalu tunggu Gradle sync.
   Jika wrapper belum ada, jalankan `gradle wrapper` di terminal Android Studio.
2. Di repo `Soalin-Bank`, tambahkan `.github/workflows/add-package.yml` dan folder `inbox/`.
   Workflow butuh `package.json` dan `scripts/` yang sudah ada di repo.
   Buat token GitHub fine-grained dengan akses ke repo `Soalin-Bank`,
   permission **Contents: Read and write**.
3. Jalankan app, lalu isi token di **Pengaturan**. Owner, repo, dan branch sudah terisi
   default (`dotleav`, `Soalin-Bank`, `main`).

## Catatan

- Token disimpan terenkripsi (`EncryptedSharedPreferences`, kunci di Android Keystore).
  Token dari versi lama dipindah otomatis lalu dihapus dari prefs biasa.
- Jika branch berubah saat menyimpan (dua orang edit bersamaan), app memuat ulang dan mencoba lagi
  sampai 3 kali sebelum menyerah.
- Hapus paket tidak bisa dibatalkan dari app. Pulihkan lewat `git revert` jika perlu.
- Format `packages/<id>.json` diubah hanya di field `title`, `category`, dan `tier`.
  Isi soal tidak disentuh.
- Dari app, field `token` disimpan saja. Owner, repo, dan branch dikunci di `GithubClient.kt`.
- Belum pernah di-build di sini. Jika ada error kompilasi, kirimkan pesannya.
