import { useEffect, useState } from 'react';

function formatBytes(bytes) {
  if (!bytes) return '2.6 MB';
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export default function App() {
  const [stats, setStats] = useState({
    count: null,
    version: '1.1.5',
    fileName: 'MANUU-WiFi.apk',
    sizeBytes: 0,
    apkAvailable: true,
    dbConnected: false,
    dbError: ''
  });
  const [downloading, setDownloading] = useState(false);
  const [error, setError] = useState('');

  async function fetchStats() {
    try {
      const res = await fetch('/api/downloads', { cache: 'no-store' });
      if (!res.ok) {
        throw new Error(`API returned ${res.status}`);
      }
      const data = await res.json();
      setStats(data);
      setError('');
    } catch (err) {
      setError(`Server not connected (${err?.message || 'network error'}).`);
    }
  }

  useEffect(() => {
    fetchStats();
  }, []);

  async function handleDownload(targetFile = 'MANUU-WiFi.apk') {
    if (downloading || !stats.apkAvailable) return;
    setDownloading(true);

    // Start direct CDN download immediately
    const link = document.createElement('a');
    link.href = `/${targetFile}`;
    link.download = targetFile;
    document.body.appendChild(link);
    link.click();
    link.remove();

    // Persist download increment in MongoDB Atlas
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
            <div className="brand-title">MANUU WIFI</div>
            <div className="brand-sub">Official Campus Auto-Login APK</div>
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
                {downloading ? 'Starting Download...' : 'Download Android (.apk)'}
              </span>
            </button>

            <button
              className="download-btn download-btn-win"
              onClick={() => handleDownload('MANUU-WiFi-Windows.zip')}
              disabled={downloading}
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
              <span>Download Windows (.zip)</span>
            </button>
          </div>

          <div className="meta-row">
            <span>Android 7.0+ ({formatBytes(stats.sizeBytes)})</span>
            <span>•</span>
            <span>Windows 10/11 (ZIP)</span>
            <span>•</span>
            <span>100% Offline Apps</span>
          </div>

          {error && <div className="notice">{error}</div>}
          {!error && !stats.dbConnected && stats.dbError && (
            <div className="notice">
              Database note: {stats.dbError}
            </div>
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
              Credentials are stored encrypted on your phone only—no external servers or tracking.
            </p>
          </article>
        </section>

        <section className="install-card">
          <h2>How to Install</h2>
          <ol>
            <li><strong>Android:</strong> Download <code>MANUU-WiFi.apk</code>, open it, and if Play Protect asks, tap <strong>More details → Install anyway</strong>.</li>
            <li><strong>Windows:</strong> Download <code>MANUU-WiFi-Windows.zip</code>, right-click → <strong>Extract All</strong>, run <code>MANUU-WiFi.exe</code> (if SmartScreen shows, click <strong>More info → Run anyway</strong>).</li>
            <li>Enter your MANUU Username &amp; Password once and tap <strong>Save Credential</strong>.</li>
          </ol>
        </section>
      </main>

      <footer className="footer">
        <span>MANUU WiFi • Author: Hayat</span>
      </footer>
    </div>
  );
}
