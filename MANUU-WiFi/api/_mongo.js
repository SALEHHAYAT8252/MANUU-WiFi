import { MongoClient } from 'mongodb';

const MONGODB_DB = (process.env.MONGODB_DB || 'manuu_wifi').trim();
export const COUNTER_DOC_ID = 'manuu_wifi_apk_downloads';

let cachedClient = null;
let cachedPromise = null;

export async function getDownloadsCollection() {
  const rawUri = (process.env.MONGODB_URI || '').trim();
  const uri = rawUri.replace(/^["']|["']$/g, '').trim();
  if (!uri) {
    throw new Error('MONGODB_URI environment variable is missing.');
  }

  if (cachedClient) {
    return cachedClient.db(MONGODB_DB).collection('downloads');
  }

  if (!cachedPromise) {
    const client = new MongoClient(uri, {
      serverSelectionTimeoutMS: 5000,
      connectTimeoutMS: 5000
    });
    cachedPromise = client
      .connect()
      .then((connected) => {
        cachedClient = connected;
        return connected;
      })
      .catch((err) => {
        cachedPromise = null;
        cachedClient = null;
        throw err;
      });
  }

  const client = await cachedPromise;
  return client.db(MONGODB_DB).collection('downloads');
}
