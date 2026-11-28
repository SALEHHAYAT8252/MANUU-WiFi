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
const APK_VERSION = '1.4.0';
const COUNTER_DOC_ID = 'manuu_wifi_apk_downloads';

const app = express();
app.use(express.json());

let statsCollection = null;
let feedbackCollection = null;
let dbConnected = false;
let memoryFallbackCount = 0;
const memoryFeedbacks = [];

function resolveApkPath() {
  const localPublicPath = path.join(__dirname, 'public', APK_FILENAME);
  if (fs.existsSync(localPublicPath)) return localPublicPath;
  const parentRootPath = path.resolve(__dirname, '..', APK_FILENAME);
  if (fs.existsSync(parentRootPath)) return parentRootPath;
  return null;
}

async function initMongo() {
  if (!MONGODB_URI) {
    console.warn('[MongoDB] MONGODB_URI is not set in .env — using in-memory fallback.');
    return;
  }

  try {
    const client = new MongoClient(MONGODB_URI, { serverSelectionTimeoutMS: 8000 });
    await client.connect();
    const db = client.db(MONGODB_DB);
    statsCollection = db.collection('downloads');
    feedbackCollection = db.collection('feedbacks');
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
    feedbackCollection = null;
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
      { $inc: { count: 1 }, $set: { updatedAt: new Date() } },
      { upsert: true, returnDocument: 'after' }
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
  } catch {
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
  } catch {
    res.status(500).json({ error: 'Failed to update download stats' });
  }
});

app.get('/api/feedbacks', async (_req, res) => {
  try {
    if (dbConnected && feedbackCollection) {
      const docs = await feedbackCollection.find({}).sort({ createdAt: -1 }).limit(100).toArray();
      return res.json({
        feedbacks: docs.map((d) => ({
          id: String(d._id),
          name: d.name || 'Student',
          type: d.type === 'issue' ? 'issue' : 'review',
          platform: d.platform || 'Android',
          rating: d.rating || 5,
          message: d.message || '',
          createdAt: d.createdAt ? new Date(d.createdAt).toISOString() : null
        })),
        dbConnected: true
      });
    }
    return res.json({ feedbacks: memoryFeedbacks, dbConnected: false });
  } catch {
    res.status(500).json({ error: 'Failed to load feedbacks' });
  }
});

app.post('/api/feedbacks', async (req, res) => {
  try {
    const name = String(req.body?.name || '').trim().slice(0, 60);
    const message = String(req.body?.message || '').trim().slice(0, 500);
    const type = String(req.body?.type || 'review').trim().toLowerCase() === 'issue' ? 'issue' : 'review';
    const platform = String(req.body?.platform || 'Android').trim() || 'Android';
    const rawRating = Number(req.body?.rating);
    const rating = Number.isFinite(rawRating) ? Math.min(5, Math.max(1, Math.round(rawRating))) : 5;

    if (name.length < 2) {
      return res.status(400).json({ error: 'Please enter your name (at least 2 characters).' });
    }
    if (message.length < 3) {
      return res.status(400).json({ error: 'Please enter your feedback or issue.' });
    }

    const item = { name, type, platform, rating, message, createdAt: new Date() };
    if (dbConnected && feedbackCollection) {
      const inserted = await feedbackCollection.insertOne(item);
      return res.status(201).json({
        feedback: {
          id: String(inserted.insertedId),
          name: item.name,
          type: item.type,
          platform: item.platform,
          rating: item.rating,
          message: item.message,
          createdAt: item.createdAt.toISOString()
        },
        dbConnected: true
      });
    }

    const memItem = {
      id: String(Date.now()),
      name: item.name,
      type: item.type,
      platform: item.platform,
      rating: item.rating,
      message: item.message,
      createdAt: item.createdAt.toISOString()
    };
    memoryFeedbacks.unshift(memItem);
    return res.status(201).json({ feedback: memItem, dbConnected: false });
  } catch {
    res.status(500).json({ error: 'Failed to submit feedback' });
  }
});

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
