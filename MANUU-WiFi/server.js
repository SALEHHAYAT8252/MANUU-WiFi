import 'dotenv/config';
import express from 'express';
import fs from 'fs';
import path from 'path';
import { fileURLToPath } from 'url';
import { MongoClient } from 'mongodb';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const PORT = Number(process.env.PORT) || 5000;
const MONGODB_URI = (process.env.MONGODB_URI || '').trim();
const MONGODB_DB = (process.env.MONGODB_DB || 'manuu_wifi').trim();
const APK_FILENAME = 'MANUU-WiFi.apk';
const APK_VERSION = '1.1.5';
const COUNTER_DOC_ID = 'manuu_wifi_apk_downloads';

const app = express();
app.use(express.json());

let statsCollection = null;
let dbConnected = false;
let memoryFallbackCount = 0;

function resolveApkPath() {
  const localPublicPath = path.join(__dirname, 'public', APK_FILENAME);
  if (fs.existsSync(localPublicPath)) return localPublicPath;
  const parentRootPath = path.resolve(__dirname, '..', APK_FILENAME);
  if (fs.existsSync(parentRootPath)) return parentRootPath;
  return null;
}

async function initMongo() {
  if (!MONGODB_URI) {
    console.warn('[MongoDB] MONGODB_URI is not set in .env — using in-memory fallback counter until configured.');
    return;
  }

  try {
    const client = new MongoClient(MONGODB_URI, {
      serverSelectionTimeoutMS: 8000
    });
    await client.connect();
    const db = client.db(MONGODB_DB);
    statsCollection = db.collection('downloads');
    await statsCollection.updateOne(
      { _id: COUNTER_DOC_ID },
      { $setOnInsert: { count: 0, createdAt: new Date() } },
      { upsert: true }
    );
    dbConnected = true;
    console.log(`[MongoDB] Connected to database "${MONGODB_DB}"`);
  } catch (err) {
    dbConnected = false;
    statsCollection = null;
    console.error('[MongoDB] Connection failed:', err.message);
  }
}

async function getDownloadCount() {
  if (dbConnected && statsCollection) {
    const doc = await statsCollection.findOne({ _id: COUNTER_DOC_ID });
    return doc?.count ?? 0;
  }
  return memoryFallbackCount;
}

async function incrementDownloadCount() {
  if (dbConnected && statsCollection) {
    const result = await statsCollection.findOneAndUpdate(
      { _id: COUNTER_DOC_ID },
      {
        $inc: { count: 1 },
        $set: { updatedAt: new Date() }
      },
      {
        upsert: true,
        returnDocument: 'after'
      }
    );
    return result?.count ?? 1;
  }
  memoryFallbackCount += 1;
  return memoryFallbackCount;
}

app.get('/api/downloads', async (_req, res) => {
  try {
    const apkPath = resolveApkPath();
    const sizeBytes = apkPath ? fs.statSync(apkPath).size : 0;
    const count = await getDownloadCount();
    res.json({
      count,
      version: APK_VERSION,
      fileName: APK_FILENAME,
      sizeBytes,
      apkAvailable: Boolean(apkPath),
      dbConnected
    });
  } catch (err) {
    res.status(500).json({ error: 'Failed to read download stats' });
  }
});

app.post('/api/downloads', async (_req, res) => {
  try {
    const apkPath = resolveApkPath();
    const sizeBytes = apkPath ? fs.statSync(apkPath).size : 0;
    const count = await incrementDownloadCount();
    res.json({
      count,
      version: APK_VERSION,
      fileName: APK_FILENAME,
      sizeBytes,
      apkAvailable: Boolean(apkPath),
      dbConnected
    });
  } catch (err) {
    res.status(500).json({ error: 'Failed to update download stats' });
  }
});

app.get('/api/download', async (_req, res) => {
  try {
    const apkPath = resolveApkPath();
    if (!apkPath) {
      return res.status(404).json({ error: 'APK file not found on server' });
    }
    await incrementDownloadCount();
    res.download(apkPath, APK_FILENAME);
  } catch (err) {
    res.status(500).json({ error: 'Download failed' });
  }
});

// Serve built React app in production
const distDir = path.join(__dirname, 'dist');
if (fs.existsSync(distDir)) {
  app.use(express.static(distDir));
  app.get('*', (_req, res) => {
    res.sendFile(path.join(distDir, 'index.html'));
  });
}

initMongo().finally(() => {
  app.listen(PORT, () => {
    console.log(`MANUU WiFi download server running on http://localhost:${PORT}`);
  });
});
