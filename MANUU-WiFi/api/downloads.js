import fs from 'fs';
import path from 'path';
import { COUNTER_DOC_ID, getDownloadsCollection } from './_mongo.js';

const APK_FILENAME = 'MANUU-WiFi.apk';
const APK_VERSION = '1.4.1';
const APK_VERSION_CODE = 33;

export default async function handler(req, res) {
  res.setHeader('Cache-Control', 'no-store');

  const apkPath = path.join(process.cwd(), 'public', APK_FILENAME);
  const sizeBytes = fs.existsSync(apkPath) ? fs.statSync(apkPath).size : 2818109;

  try {
    const col = await getDownloadsCollection();

    if (req.method === 'POST') {
      const result = await col.findOneAndUpdate(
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
      const count = result?.count ?? 1;
      return res.status(200).json({
        count,
        version: APK_VERSION,
        versionCode: APK_VERSION_CODE,
        fileName: APK_FILENAME,
        sizeBytes,
        apkAvailable: true,
        dbConnected: true
      });
    }

    const doc = await col.findOne({ _id: COUNTER_DOC_ID });
    return res.status(200).json({
      count: doc?.count ?? 0,
      version: APK_VERSION,
      versionCode: APK_VERSION_CODE,
      fileName: APK_FILENAME,
      sizeBytes,
      apkAvailable: true,
      dbConnected: true
    });
  } catch (err) {
    return res.status(200).json({
      count: null,
      version: APK_VERSION,
      versionCode: APK_VERSION_CODE,
      fileName: APK_FILENAME,
      sizeBytes,
      apkAvailable: true,
      dbConnected: false,
      dbError: err?.message || 'Database connection failed'
    });
  }
}
