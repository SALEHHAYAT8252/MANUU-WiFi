import fs from 'fs';
import path from 'path';
import { COUNTER_DOC_ID, getDownloadsCollection } from './_mongo.js';

const APK_FILENAME = 'MANUU-WiFi.apk';
const APK_VERSION = '1.1.5';

export default async function handler(_req, res) {
  try {
    const apkPath = path.join(process.cwd(), 'public', APK_FILENAME);
    const sizeBytes = fs.existsSync(apkPath) ? fs.statSync(apkPath).size : 2724289;

    const col = await getDownloadsCollection();
    let count = 0;
    let dbConnected = false;

    if (col) {
      dbConnected = true;
      const doc = await col.findOne({ _id: COUNTER_DOC_ID });
      count = doc?.count ?? 0;
    }

    res.setHeader('Cache-Control', 'no-store');
    res.status(200).json({
      count,
      version: APK_VERSION,
      fileName: APK_FILENAME,
      sizeBytes,
      apkAvailable: true,
      dbConnected
    });
  } catch (err) {
    res.status(500).json({ error: 'Failed to read download stats' });
  }
}
