import { MongoClient } from 'mongodb';

const MONGODB_DB = (process.env.MONGODB_DB || 'manuu_wifi').trim();
export const COUNTER_DOC_ID = 'manuu_wifi_apk_downloads';

let cachedClient = null;
let cachedPromise = null;

export async function getDownloadsCollection() {
  const uri = (process.env.MONGODB_URI || '').trim();
  if (!uri) return null;

  if (cachedClient) {
    return cachedClient.db(MONGODB_DB).collection('downloads');
  }

  if (!cachedPromise) {
    const client = new MongoClient(uri, { serverSelectionTimeoutMS: 8000 });
    cachedPromise = client.connect().then((connected) => {
      cachedClient = connected;
      return connected;
    });
  }

  const client = await cachedPromise;
  return client.db(MONGODB_DB).collection('downloads');
}
