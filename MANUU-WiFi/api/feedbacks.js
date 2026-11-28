import { getFeedbackCollection } from './_mongo.js';

const ALLOWED_TYPES = new Set(['review', 'issue']);
const ALLOWED_PLATFORMS = new Set(['Android', 'Windows', 'macOS', 'Other']);

export default async function handler(req, res) {
  res.setHeader('Cache-Control', 'no-store');

  try {
    const col = await getFeedbackCollection();

    if (req.method === 'POST') {
      const body = typeof req.body === 'string' ? JSON.parse(req.body || '{}') : (req.body || {});
      const name = String(body.name || '').trim().slice(0, 60);
      const message = String(body.message || '').trim().slice(0, 500);
      const rawType = String(body.type || 'review').trim().toLowerCase();
      const type = ALLOWED_TYPES.has(rawType) ? rawType : 'review';
      const rawPlatform = String(body.platform || 'Android').trim();
      const platform = ALLOWED_PLATFORMS.has(rawPlatform) ? rawPlatform : 'Android';
      const rawRating = Number(body.rating);
      const rating = Number.isFinite(rawRating) ? Math.min(5, Math.max(1, Math.round(rawRating))) : 5;

      if (name.length < 2) {
        return res.status(400).json({ error: 'Please enter your name (at least 2 characters).' });
      }
      if (message.length < 3) {
        return res.status(400).json({ error: 'Please describe your feedback or issue.' });
      }

      const doc = {
        name,
        type,
        platform,
        rating,
        message,
        createdAt: new Date()
      };
      const inserted = await col.insertOne(doc);

      return res.status(201).json({
        feedback: {
          id: String(inserted.insertedId),
          name: doc.name,
          type: doc.type,
          platform: doc.platform,
          rating: doc.rating,
          message: doc.message,
          createdAt: doc.createdAt.toISOString()
        },
        dbConnected: true
      });
    }

    const docs = await col
      .find({})
      .sort({ createdAt: -1 })
      .limit(100)
      .toArray();

    const feedbacks = docs.map((d) => ({
      id: String(d._id),
      name: d.name || 'Student',
      type: d.type === 'issue' ? 'issue' : 'review',
      platform: d.platform || 'Android',
      rating: d.rating || 5,
      message: d.message || '',
      createdAt: d.createdAt ? new Date(d.createdAt).toISOString() : null
    }));

    return res.status(200).json({ feedbacks, dbConnected: true });
  } catch (err) {
    return res.status(200).json({
      feedbacks: [],
      dbConnected: false,
      dbError: err?.message || 'Database connection failed'
    });
  }
}
