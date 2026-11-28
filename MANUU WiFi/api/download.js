import { COUNTER_DOC_ID, getDownloadsCollection } from './_mongo.js';

export default async function handler(_req, res) {
  try {
    const col = await getDownloadsCollection();
    if (col) {
      await col.findOneAndUpdate(
        { _id: COUNTER_DOC_ID },
        {
          $inc: { count: 1 },
          $set: { updatedAt: new Date() }
        },
        { upsert: true }
      );
    }
  } catch {
    // Still let the user download the APK even if stats write has a transient error.
  }

  res.setHeader('Cache-Control', 'no-store');
  res.redirect(302, '/MANUU-WiFi.apk');
}
