# MANUU WiFi — React Download Portal

Single-page React + MongoDB Atlas web app to distribute `MANUU-WiFi.apk` and track total downloads across all users.

## Deploy on Vercel (Recommended)

1. Import `https://github.com/SALEHHAYAT8252/MANUU-WiFi` in **Vercel**.
2. Set **Root Directory** to `MANUU-WiFi` (Framework Preset: **Vite**).
3. Add **Environment Variables** in Vercel:
   - `MONGODB_URI` = your MongoDB Atlas connection string
   - `MONGODB_DB` = `manuu_wifi`
4. Click **Deploy**.
   - Vercel serves `public/MANUU-WiFi.apk` directly from its CDN (`/MANUU-WiFi.apk`) and runs `/api/downloads` and `/api/download` via `api/` serverless functions.

## Run Locally

```powershell
npm install
npm run build
npm start
```
Open `http://localhost:5000`.
