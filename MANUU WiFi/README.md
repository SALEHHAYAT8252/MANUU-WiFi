# MANUU WiFi — React Download Portal

Single-page React + Express + MongoDB Atlas web app to distribute `MANUU-WiFi.apk` and track total downloads across all users.

## Setup

1. Put your MongoDB Atlas connection string in `.env`:
   ```env
   MONGODB_URI=mongodb+srv://<user>:<password>@<cluster>/manuu_wifi?retryWrites=true&w=majority
   MONGODB_DB=manuu_wifi
   PORT=5000
   ```
2. Install dependencies:
   ```powershell
   npm install
   ```
3. Run in development (Vite + Express API):
   ```powershell
   npm run dev
   ```
4. Build and run production server:
   ```powershell
   npm run build
   npm start
   ```
   Open `http://localhost:5000`.
