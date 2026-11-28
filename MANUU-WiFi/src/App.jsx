import { useEffect, useState } from 'react';

function formatBytes(bytes) {
  if (!bytes) return '2.6 MB';
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

function formatDate(iso) {
  if (!iso) return '';
  try {
    return new Date(iso).toLocaleDateString(undefined, {
      day: 'numeric',
      month: 'short',
      year: 'numeric'
    });
  } catch {
    return '';
  }
}

const HOW_TO_USE_CARDS = [
  {
    number: 1,
    title: 'Download the App',
    text: (
      <>
        Tap <strong>Download Android (.apk)</strong> above. If Chrome displays{' '}
        <em>&ldquo;File might be harmful&rdquo;</em> (standard for any APK outside Play Store), tap{' '}
        <strong>Download anyway</strong> and open the file.
      </>
    )
  },
  {
    number: 2,
    title: 'Allow Install Prompt',
    text: (
      <>
        If Google Play Protect prompts, tap <strong>More details → Install anyway</strong>. If that
        option is hidden, open <strong>Play Store → Profile → Play Protect → Settings</strong>,
        temporarily pause scanning, install the app, and turn it back on.
      </>
    )
  },
  {
    number: 3,
    title: 'Pick Strong Campus Wi-Fi',
    text: (
      <>
        Connect to campus Wi-Fi, or tap <strong>Select Wi-Fi</strong> inside the app to view
        graphical signal bars and choose the strongest 5 GHz point in range.
      </>
    )
  },
  {
    number: 4,
    title: 'Save Credential & Stay Online',
    text: (
      <>
        Enter your MANUU <strong>Username</strong> and <strong>Password</strong> once and tap{' '}
        <strong>Save Credential</strong>. Once the circle turns <strong>green</strong>, the app
        auto-logs in across rooms and guards against stalls.
      </>
    )
  }
];

export default function App() {
  const [stats, setStats] = useState({
    count: null,
    version: '1.4.0',
    versionCode: 32,
    fileName: 'MANUU-WiFi.apk',
    sizeBytes: 0,
    apkAvailable: true,
    dbConnected: false,
    dbError: ''
  });
  const [releaseNotes, setReleaseNotes] = useState(
    'Fixed slow portal probing spinner, BSSID-to-SSID recovery for auto-switching, suggestion ranking priority bug, and added 1-tap Save Campus Wi-Fi flow on Android 11+.'
  );
  const [downloading, setDownloading] = useState(false);
  const [error, setError] = useState('');

  const [feedbacks, setFeedbacks] = useState([]);
  const [loadingFeedbacks, setLoadingFeedbacks] = useState(true);
  const [filterTab, setFilterTab] = useState('all');

  const [name, setName] = useState('');
  const [feedbackType, setFeedbackType] = useState('review');
  const [platform, setPlatform] = useState('Android');
  const [rating, setRating] = useState(5);
  const [message, setMessage] = useState('');
  const [submittingFeedback, setSubmittingFeedback] = useState(false);
  const [feedbackNotice, setFeedbackNotice] = useState({ type: '', text: '' });

  async function fetchStats() {
    try {
      const res = await fetch('/api/downloads', { cache: 'no-store' });
      if (!res.ok) throw new Error(`API returned ${res.status}`);
      const data = await res.json();
      setStats(data);
      setError('');
    } catch (err) {
      setError(`Server not connected (${err?.message || 'network error'}).`);
    }
  }

  async function fetchFeedbacks() {
    try {
      const res = await fetch('/api/feedbacks', { cache: 'no-store' });
      if (res.ok) {
        const data = await res.json();
        setFeedbacks(Array.isArray(data.feedbacks) ? data.feedbacks : []);
      }
    } catch {
      // ignore initial feedback fetch errors
    } finally {
      setLoadingFeedbacks(false);
    }
  }

  async function fetchVersionInfo() {
    try {
      const res = await fetch('/version.json', { cache: 'no-store' });
      if (res.ok) {
        const info = await res.json();
        if (info?.versionName) {
          setStats((prev) => ({
            ...prev,
            version: info.versionName,
            versionCode: info.versionCode || prev.versionCode
          }));
        }
        if (info?.notes) setReleaseNotes(info.notes);
      }
    } catch {
      // keep fallback version
    }
  }

  useEffect(() => {
    fetchStats();
    fetchVersionInfo();
    fetchFeedbacks();
  }, []);

  async function handleDownload(targetFile = 'MANUU-WiFi.apk') {
    if (downloading || !stats.apkAvailable) return;
    setDownloading(true);

    const link = document.createElement('a');
    link.href = `/${targetFile}`;
    link.download = targetFile;
    document.body.appendChild(link);
    link.click();
    link.remove();

    try {
      const res = await fetch('/api/downloads', {
        method: 'POST',
        cache: 'no-store',
        keepalive: true
      });
      if (res.ok) {
        const data = await res.json();
        setStats(data);
        setError('');
      }
    } catch {
      // Keep download working even if counter request fails
    } finally {
      setTimeout(() => setDownloading(false), 1000);
    }
  }

  async function handleSubmitFeedback(e) {
    e.preventDefault();
    setFeedbackNotice({ type: '', text: '' });

    const cleanName = name.trim();
    const cleanMsg = message.trim();
    if (cleanName.length < 2) {
      setFeedbackNotice({ type: 'error', text: 'Please enter your name (at least 2 characters).' });
      return;
    }
    if (cleanMsg.length < 3) {
      setFeedbackNotice({
        type: 'error',
        text: feedbackType === 'issue'
          ? 'Please describe the problem you are facing.'
          : 'Please write your feedback message.'
      });
      return;
    }

    setSubmittingFeedback(true);
    try {
      const res = await fetch('/api/feedbacks', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name: cleanName,
          type: feedbackType,
          platform,
          rating,
          message: cleanMsg
        })
      });
      const data = await res.json();
      if (!res.ok) {
        throw new Error(data.error || 'Could not submit feedback.');
      }
      if (data.feedback) {
        setFeedbacks((prev) => [data.feedback, ...prev]);
      } else {
        fetchFeedbacks();
      }
      setName('');
      setFeedbackType('review');
      setPlatform('Android');
      setRating(5);
      setMessage('');
      setFeedbackNotice({
        type: 'success',
        text: 'Thank you! Your feedback has been submitted.'
      });
    } catch (err) {
      setFeedbackNotice({
        type: 'error',
        text: err?.message || 'Failed to submit feedback. Please try again.'
      });
    } finally {
      setSubmittingFeedback(false);
    }
  }

  const visibleFeedbacks = feedbacks.filter((fb) =>
    filterTab === 'all' ? true : (fb.type || 'review') === filterTab
  );

  return (
    <div className="page">
      <header className="topbar">
        <div className="brand">
          <svg className="logo" viewBox="0 0 48 48" aria-hidden="true">
            <path
              d="M24 3L41 9.8V23.2C41 34.4 33.6 43.8 24 46.6C14.4 43.8 7 34.4 7 23.2V9.8L24 3Z"
              fill="#163A63"
              stroke="#38BDF8"
              strokeWidth="2"
            />
            <path
              d="M13 20.5C19.2 14.5 28.8 14.5 35 20.5"
              fill="none"
              stroke="#38BDF8"
              strokeWidth="3.2"
              strokeLinecap="round"
            />
            <path
              d="M17.2 25.5C21 21.8 27 21.8 30.8 25.5"
              fill="none"
              stroke="#FFFFFF"
              strokeWidth="3.2"
              strokeLinecap="round"
            />
            <path
              d="M25.2 28L20 35.2H23.8L22.6 40.5L28.2 33H24.4L25.2 28Z"
              fill="#10B981"
            />
          </svg>
          <div>
            <div className="brand-title">ManuuNet</div>
            <div className="brand-sub">Official Campus Auto-Login App</div>
          </div>
        </div>
        <span className="version-pill">v{stats.version}</span>
      </header>

      <main className="container">
        <section className="hero-card">
          <div className="counter-badge">
            <span className="pulse-dot" />
            <span className="counter-number">
              {stats.count === null ? '...' : stats.count.toLocaleString()}
            </span>
            <span className="counter-label">Total Downloads</span>
          </div>

          <h1>One-Time Login for MANUU Campus Wi-Fi</h1>
          <p className="hero-desc">
            Save your MANUU Wi-Fi credentials offline once. Automatically logs in across
            every room and keeps your session active before the 3-hour timeout.
          </p>

          <div className="download-actions">
            <button
              className="download-btn"
              onClick={() => handleDownload('MANUU-WiFi.apk')}
              disabled={downloading || !stats.apkAvailable}
            >
              <svg width="22" height="22" viewBox="0 0 24 24" fill="none" aria-hidden="true">
                <path
                  d="M12 3V15M12 15L7 10M12 15L17 10M4 19H20"
                  stroke="currentColor"
                  strokeWidth="2.2"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                />
              </svg>
              <span>
                {downloading ? 'Starting Download...' : `Download Android v${stats.version} (.apk)`}
              </span>
            </button>
          </div>

          <div className="meta-row">
            <span>Latest Release: v{stats.version}</span>
            <span>•</span>
            <span>Android 7.0+ ({formatBytes(stats.sizeBytes)})</span>
            <span>•</span>
            <span>100% Offline APK</span>
          </div>

          {releaseNotes && (
            <div className="release-note">
              <strong>Update Notes (v{stats.version}):</strong> {releaseNotes}
            </div>
          )}

          {error && <div className="notice">{error}</div>}
          {!error && !stats.dbConnected && stats.dbError && (
            <div className="notice">Database note: {stats.dbError}</div>
          )}
        </section>

        <section className="features-grid">
          <article className="feature-card">
            <h3>Room-to-Room Auto Login</h3>
            <p>
              Automatically detects new firewall sessions when moving between rooms or access points.
            </p>
          </article>
          <article className="feature-card">
            <h3>No 3-Hour Logout</h3>
            <p>
              Refreshes your portal keepalive automatically in the background before the 3-hour limit expires.
            </p>
          </article>
          <article className="feature-card">
            <h3>Encrypted &amp; Offline</h3>
            <p>
              Credentials are stored encrypted on your device only—no external servers or tracking.
            </p>
          </article>
        </section>

        <section className="install-card">
          <div className="how-to-header">
            <h2>How to Use</h2>
            <p className="how-to-sub">Follow these numbered cards in order to get started smoothly.</p>
          </div>
          <div className="how-to-grid">
            {HOW_TO_USE_CARDS.map((item) => (
              <article key={item.number} className="how-to-item-card">
                <div className="how-to-item-top">
                  <span className="how-to-num-badge">{item.number}</span>
                  <h3>{item.title}</h3>
                </div>
                <p>{item.text}</p>
              </article>
            ))}
          </div>
        </section>

        {/* Feedback / Issue Report Form */}
        <section className="feedback-form-card">
          <h2>Share Feedback or Report an Issue</h2>
          <p className="section-sub">
            Let us know how well ManuuNet works for you, or raise any issue you face in your room or device.
          </p>

          <form onSubmit={handleSubmitFeedback} className="feedback-form">
            <div className="type-toggle-row">
              <button
                type="button"
                className={`type-pill ${feedbackType === 'review' ? 'active-review' : ''}`}
                onClick={() => setFeedbackType('review')}
              >
                App Working / Review
              </button>
              <button
                type="button"
                className={`type-pill ${feedbackType === 'issue' ? 'active-issue' : ''}`}
                onClick={() => setFeedbackType('issue')}
              >
                Report a Problem / Issue
              </button>
            </div>

            <div className="form-row-3">
              <div className="form-group">
                <label htmlFor="fb-name">Your Name</label>
                <input
                  id="fb-name"
                  type="text"
                  maxLength={60}
                  placeholder="Enter your name"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                />
              </div>

              <div className="form-group">
                <label htmlFor="fb-platform">Device</label>
                <select
                  id="fb-platform"
                  value={platform}
                  onChange={(e) => setPlatform(e.target.value)}
                >
                  <option value="Android">Android (.apk)</option>
                  <option value="Other">Other</option>
                </select>
              </div>

              <div className="form-group">
                <label>Rating</label>
                <div className="star-picker" role="group" aria-label="Rating">
                  {[1, 2, 3, 4, 5].map((star) => (
                    <button
                      key={star}
                      type="button"
                      className={`star-btn ${star <= rating ? 'active' : ''}`}
                      onClick={() => setRating(star)}
                      aria-label={`${star} star${star > 1 ? 's' : ''}`}
                    >
                      ★
                    </button>
                  ))}
                </div>
              </div>
            </div>

            <div className="form-group">
              <label htmlFor="fb-message">
                {feedbackType === 'issue' ? 'Describe the Problem / Issue' : 'Your Feedback'}
              </label>
              <textarea
                id="fb-message"
                rows={3}
                maxLength={500}
                placeholder={
                  feedbackType === 'issue'
                    ? 'Mention your phone model, room/hostel, and what problem happened...'
                    : 'Write how well App working'
                }
                value={message}
                onChange={(e) => setMessage(e.target.value)}
              />
            </div>

            {feedbackNotice.text && (
              <div className={`feedback-alert ${feedbackNotice.type}`}>
                {feedbackNotice.text}
              </div>
            )}

            <button
              type="submit"
              className="submit-feedback-btn"
              disabled={submittingFeedback}
            >
              {submittingFeedback
                ? 'Submitting...'
                : feedbackType === 'issue'
                  ? 'Submit Issue'
                  : 'Submit Feedback'}
            </button>
          </form>
        </section>

        {/* Feedbacks List Section */}
        <section className="feedbacks-section">
          <div className="feedbacks-top-bar">
            <div className="feedbacks-header">
              <h2>Feedbacks</h2>
              <span className="feedback-count-pill">{feedbacks.length}</span>
            </div>

            <div className="filter-tabs">
              <button
                type="button"
                className={`filter-tab ${filterTab === 'all' ? 'active' : ''}`}
                onClick={() => setFilterTab('all')}
              >
                All
              </button>
              <button
                type="button"
                className={`filter-tab ${filterTab === 'review' ? 'active' : ''}`}
                onClick={() => setFilterTab('review')}
              >
                Reviews
              </button>
              <button
                type="button"
                className={`filter-tab ${filterTab === 'issue' ? 'active' : ''}`}
                onClick={() => setFilterTab('issue')}
              >
                Issues
              </button>
            </div>
          </div>

          {loadingFeedbacks ? (
            <p className="empty-feedback">Loading feedbacks...</p>
          ) : visibleFeedbacks.length === 0 ? (
            <p className="empty-feedback">
              {feedbacks.length === 0
                ? 'No feedback yet. Be the first to share your experience!'
                : 'No entries in this category yet.'}
            </p>
          ) : (
            <div className="feedback-list">
              {visibleFeedbacks.map((fb) => (
                <article key={fb.id} className="feedback-item">
                  <div className="feedback-item-top">
                    <div className="feedback-meta-left">
                      <span className="feedback-author">{fb.name}</span>
                      <span className={`kind-badge ${fb.type === 'issue' ? 'kind-issue' : 'kind-review'}`}>
                        {fb.type === 'issue' ? 'Issue' : 'Review'}
                      </span>
                      {fb.platform && <span className="platform-tag">{fb.platform}</span>}
                    </div>
                    <span className="feedback-stars" aria-label={`${fb.rating} out of 5 stars`}>
                      {'★'.repeat(fb.rating)}{'☆'.repeat(5 - fb.rating)}
                    </span>
                  </div>
                  <p className="feedback-text">{fb.message}</p>
                  {fb.createdAt && (
                    <div className="feedback-date">{formatDate(fb.createdAt)}</div>
                  )}
                </article>
              ))}
            </div>
          )}
        </section>
        {/* Developer Card */}
        <a
          className="developer-card"
          href="https://www.linkedin.com/in/saleh-hayat-9504ab260"
          target="_blank"
          rel="noopener noreferrer"
          aria-label="Saleh Hayat — MCA 2nd Year, Open LinkedIn Profile"
        >
          <div className="developer-card-left">
            <div className="developer-avatar" aria-hidden="true">SH</div>
            <div>
              <div className="developer-eyebrow">Developer</div>
              <div className="developer-name">Saleh Hayat</div>
              <div className="developer-role">MCA 2nd Year</div>
            </div>
          </div>
          <span className="developer-linkedin-btn">
            <svg
              className="linkedin-icon"
              viewBox="0 0 24 24"
              width="20"
              height="20"
              aria-hidden="true"
            >
              <path
                fill="currentColor"
                d="M19 3a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h14m-.5 15.5v-5.3a3.26 3.26 0 0 0-3.26-3.26c-.85 0-1.84.52-2.28 1.3v-1.11h-2.79v8.37h2.79v-4.93c0-.77.62-1.4 1.39-1.4a1.4 1.4 0 0 1 1.4 1.4v4.93h2.75M6.88 8.56a1.68 1.68 0 0 0 1.68-1.68c0-.93-.75-1.69-1.68-1.69a1.69 1.69 0 0 0-1.69 1.69c0 .93.76 1.68 1.69 1.68m1.39 9.94v-8.37H5.5v8.37h2.77z"
              />
            </svg>
            <span>Connect on LinkedIn</span>
            <span className="linkedin-arrow" aria-hidden="true">↗</span>
          </span>
        </a>
      </main>

      <footer className="footer">
        <span>ManuuNet • Developer: Saleh Hayat (MCA 2nd Year)</span>
      </footer>
    </div>
  );
}
