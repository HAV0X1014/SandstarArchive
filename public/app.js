const POST_LIMIT = 24;
const ADMIN_LIMIT = 10;

const app = document.getElementById('app');
const authSection = document.getElementById('authSection');
const searchBar = document.getElementById('searchBar');
const searchResults = document.getElementById('searchResults');
const filterDropdown = document.getElementById('filterDropdown');
const imageSearchInput = document.getElementById('imageSearchInput');
const authModal = document.getElementById('authModal');
const loginForm = document.getElementById('loginForm');
const registerForm = document.getElementById('registerForm');

const state = {
    user: { loggedIn: false, id: null, username: null, role: 'Read' },
    ratings: { content: [], safety: [] },
    filters: { content: [], safety: [], sort: 'newest' },
    pageCache: {},
    accountCache: {},
    urlKey: location.pathname + location.search,
    loading: false,
    searchTimer: null
};

const canWrite = () => state.user.role === 'Write' || state.user.role === 'Execute';
const canExecute = () => state.user.role === 'Execute';

const esc = (v) => String(v ?? '').replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
}[c]));

const filenameOf = (path) => String(path || '').split(/[\\/]/).pop();
const mediaSrc = (m) => `/images/${encodeURIComponent(m.contentRating)}/${encodeURIComponent(m.safetyRating)}/${encodeURIComponent(filenameOf(m.localPath))}`;
const thumbSrc = (m) => `/api/media/${encodeURIComponent(m.id)}/thumbnail`;

async function api(url, { method = 'GET', body, raw } = {}) {
    const opts = { method, headers: {} };
    if (body !== undefined) {
        opts.headers['Content-Type'] = 'application/json';
        opts.body = JSON.stringify(body);
    } else if (raw) {
        opts.body = raw;
    }
    const res = await fetch(url, opts);
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || data.message || `Request failed (${res.status})`);
    return data;
}

// --- NAVIGATION & CACHING ---

function saveScroll() {
    (state.pageCache[state.urlKey] ||= {}).scrollY = window.scrollY;
}

function navigateTo(url) {
    saveScroll();
    history.pushState({}, '', url);
    state.urlKey = location.pathname + location.search;
    router();
}

function isPlainClick(e) {
    return e.button === 0 && !e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey;
}

// --- AUTH ---

function renderAuth() {
    if (!state.user.loggedIn) {
        authSection.innerHTML = `<button type="button" class="btn btn-primary" id="openAuthBtn">Log In / Sign Up</button>`;
        return;
    }
    authSection.innerHTML = `
        ${canExecute() ? `<button type="button" class="btn btn-primary" data-nav="/admin">Admin</button>` : ''}
        <a href="/me" data-nav="/me" style="font-size:0.85rem;color:var(--secondary);font-weight:700;">${esc(state.user.username)}</a>
        <button type="button" class="btn btn-danger" id="logoutBtn">Logout</button>
    `;
}

function openAuthModal(mode = 'login') {
    authModal.classList.remove('hidden');
    loginForm.classList.toggle('hidden', mode !== 'login');
    registerForm.classList.toggle('hidden', mode === 'login');
}

function closeAuthModal() {
    authModal.classList.add('hidden');
}

loginForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    try {
        await api('/api/login', {
            method: 'POST',
            body: {
                identifier: document.getElementById('loginIdentifier').value.trim(),
                password: document.getElementById('loginPassword').value
            }
        });
        location.reload();
    } catch (err) {
        alert(err.message);
    }
});

registerForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    const username = document.getElementById('regUsername').value.trim();
    const email = document.getElementById('regEmail').value.trim();
    const password = document.getElementById('regPassword').value;
    const inviteKey = document.getElementById('regInvite').value.trim();

    if (!username || password.length < 6 || !inviteKey) {
        return alert('Username, Password (min 6 chars), and Invite Key are required.');
    }

    try {
        await api('/api/auth/register', {
            method: 'POST',
            body: email ? { username, email, password, inviteKey } : { username, password, inviteKey }
        });
        alert('Registration successful! You can now log in.');
        openAuthModal('login');
        document.getElementById('loginIdentifier').value = username;
        document.getElementById('loginPassword').value = '';
    } catch (err) {
        alert(err.message);
    }
});

// --- RATING HELPERS ---

function ratingOptions(type, current) {
    const list = (type === 'Content' ? state.ratings.content : state.ratings.safety).filter((x) => x !== 'Waiting');
    if (current === 'Waiting' && !list.includes('Waiting')) list.unshift('Waiting');
    return list.map((o) => `<option value="${esc(o)}" ${current === o ? 'selected' : ''}>${esc(o)}</option>`).join('');
}

function ratingControls(id, targetType, content, safety, compact = false) {
    if (!canWrite()) {
        return compact
            ? `<span>${esc(content)} / ${esc(safety)}</span>`
            : `<div class="controls">Content: ${esc(content)} &nbsp; Safety: ${esc(safety)}</div>`;
    }
    const cls = compact ? 'compact-select' : 'compact-select';
    const contentSel = `<select class="${cls} rating-select" data-id="${esc(id)}" data-target="${targetType}" data-kind="Content">${ratingOptions('Content', content)}</select>`;
    const safetySel = `<select class="${cls} rating-select" data-id="${esc(id)}" data-target="${targetType}" data-kind="Safety">${ratingOptions('Safety', safety)}</select>`;
    return compact
        ? `${contentSel}${safetySel}`
        : `<div class="controls">Content: ${contentSel} Safety: ${safetySel}</div>`;
}

async function updateRating(id, targetType, ratingType, value) {
    const endpoint = targetType === 'post' ? `/api/posts/${id}` : `/api/media/${id}`;
    const body = ratingType === 'Content' ? { contentRating: value } : { safetyRating: value };

    try {
        await api(endpoint, { method: 'PATCH', body });
        Object.values(state.pageCache).forEach((entry) => {
            entry.posts?.forEach((p) => {
                if (targetType === 'post' && String(p.postId) === String(id)) {
                    Object.assign(p, body);
                } else if (targetType === 'media') {
                    p.media?.forEach((m) => {
                        if (String(m.id) === String(id)) Object.assign(m, body);
                    });
                }
            });
        });
    } catch (err) {
        alert(`Failed to update rating: ${err.message}`);
    }
}

// --- FILTERS ---

function renderFilterMenu() {
    const checkboxGroup = (title, items, cls, selected) => `
        <div class="filter-group">
            <h4>${title}</h4>
            <small class="filter-hint">Leave all unchecked for ANY</small>
            ${items.map((r) => `
                <label class="filter-label">
                    <input type="checkbox" class="${cls}" value="${esc(r)}" ${selected.includes(r) ? 'checked' : ''}>
                    ${esc(r)}
                </label>
            `).join('')}
        </div>`;

    filterDropdown.innerHTML = `
        <div class="filter-group">
            <h4>Sort By</h4>
            <select id="sortSelect">
                <option value="newest" ${state.filters.sort === 'newest' ? 'selected' : ''}>Newest First</option>
                <option value="oldest" ${state.filters.sort === 'oldest' ? 'selected' : ''}>Oldest First</option>
                <option value="random" ${state.filters.sort === 'random' ? 'selected' : ''}>Randomize</option>
            </select>
        </div>
        ${checkboxGroup('Content Ratings', state.ratings.content, 'content-filter', state.filters.content)}
        ${checkboxGroup('Safety Ratings', state.ratings.safety, 'safety-filter', state.filters.safety)}
        <button type="button" class="btn btn-primary btn-block" id="applyFiltersBtn">Apply Filters</button>
    `;
}

// --- ROUTER ---

function router() {
    const parts = location.pathname.replace(/^\/+|\/+$/g, '').split('/').filter(Boolean);
    const page = Math.max(1, parseInt(new URLSearchParams(location.search).get('page'), 10) || 1);

    if (parts.length === 0 || (parts.length === 1 && parts[0] === 'index.html')) {
        return renderFeedView(null, page);
    }
    if (parts[0] === 'artists') return renderAllArtistsView();
    if (parts[0] === 'artist' && parts[1]) return renderArtistView(parts[1]);
    if (parts[0] === 'account' && parts[1]) return renderAccountView(parts[1], page);
    if (parts[0] === 'post' && parts[1]) return renderPostDetail(parts[1]);
    if (parts[0] === 'media' && parts[1]) return renderMediaDetail(parts[1]);
    if (parts[0] === 'me') return renderProfileView();
    if (parts[0] === 'admin') {
        if (parts[1] === 'keys') return renderAdminKeysView(page);
        if (parts[1] === 'users') return renderAdminUsersView(page);
        return renderAdminView();
    }
    return renderFeedView(null, page);
}

// --- FEED & GALLERY ---

async function renderFeedView(twitterId, page) {
    app.innerHTML = `
        <div class="page-container"><h1>Global Feed</h1></div>
        <div id="gallery" class="gallery"></div>
        <div id="pagination" class="pagination"></div>
    `;
    await loadPostsPage(null, page);
}

async function loadPostsPage(twitterId, pageNum) {
    if (state.loading) return;
    const key = location.pathname + location.search;
    const cached = state.pageCache[key];

    if (cached?.posts) {
        renderPosts(cached.posts, pageNum, twitterId);
        window.scrollTo(0, cached.scrollY || 0);
        return;
    }

    state.loading = true;
    try {
        const params = new URLSearchParams({
            limit: POST_LIMIT,
            offset: (pageNum - 1) * POST_LIMIT,
            sort: state.filters.sort
        });
        state.filters.content.forEach((c) => params.append('content', c));
        state.filters.safety.forEach((s) => params.append('safety', s));

        const base = twitterId ? `/api/accounts/${encodeURIComponent(twitterId)}/posts` : '/api/posts';
        const posts = await api(`${base}?${params.toString()}`);

        state.pageCache[key] = { posts, scrollY: 0 };
        renderPosts(posts, pageNum, twitterId);
        window.scrollTo(0, 0);
    } catch (err) {
        document.getElementById('gallery').innerHTML = `<p style="padding:20px;">Failed to load posts: ${esc(err.message)}</p>`;
    } finally {
        state.loading = false;
    }
}

function renderPosts(posts, pageNum, twitterId) {
    const gallery = document.getElementById('gallery');
    if (!posts.length) {
        gallery.innerHTML = '<p style="padding:20px;">No more posts available.</p>';
    } else {
        gallery.innerHTML = posts.map((post) => {
            const shown = post.media.slice(0, 4);
            const extra = post.media.length - 4;
            const rows = [];

            for (let i = 0; i < shown.length; i += 2) {
                const items = shown.slice(i, i + 2).map((m, idx) => {
                    const isLastExtra = (i + idx === 3) && extra > 0;
                    const mediaEl = m.mediaType.includes('mp4')
                        ? `<video src="${mediaSrc(m)}" controls></video>`
                        : `<a href="/post/${esc(post.postId)}" data-nav="/post/${esc(post.postId)}" style="display:block;width:100%;height:100%;">
                               <img src="${thumbSrc(m)}" loading="lazy" alt="">
                           </a>`;
                    return `
                        <div class="card-media-item">
                            ${mediaEl}
                            ${isLastExtra ? `<div class="more-media-overlay">+${extra}</div>` : ''}
                            <div class="card-overlay">${ratingControls(m.id, 'media', m.contentRating, m.safetyRating, true)}</div>
                        </div>`;
                }).join('');
                rows.push(`<div class="card-media-row">${items}</div>`);
            }

            return `
                <article class="post-card" data-card-nav="/post/${esc(post.postId)}">
                    <div class="card-media-grid">${rows.join('')}</div>
                    <div class="card-footer">
                        <a href="/post/${esc(post.postId)}" data-nav="/post/${esc(post.postId)}" style="color:inherit;text-decoration:none;display:block;">
                            <div class="card-header">
                                <span class="card-author">${esc(post.screenName)}</span>
                                <span class="card-date">${new Date(post.postDate * 1000).toLocaleDateString()}</span>
                            </div>
                            <div class="card-caption">${esc(post.postText)}</div>
                        </a>
                        ${canWrite() ? `
                            <div class="card-rating">
                                <span>Post Rating:</span>
                                ${ratingControls(post.postId, 'post', post.contentRating, post.safetyRating, true)}
                            </div>` : ''}
                    </div>
                </article>`;
        }).join('');
    }

    const base = twitterId ? `/account/${encodeURIComponent(twitterId)}` : '/';
    const pageUrl = (p) => `${base}?page=${p}`;
    document.getElementById('pagination').innerHTML = `
        <button type="button" class="page-btn" ${pageNum <= 1 ? 'disabled' : ''} data-nav="${pageUrl(pageNum - 1)}">Previous Page</button>
        <span class="pagination-text">Page ${pageNum}</span>
        <button type="button" class="page-btn" ${posts.length < POST_LIMIT ? 'disabled' : ''} data-nav="${pageUrl(pageNum + 1)}">Next Page</button>
    `;
}

// --- ARTISTS & ACCOUNTS ---

async function renderAllArtistsView() {
    const key = location.pathname + location.search;

    app.innerHTML = `
        <div class="page-container">
            <div class="page-header">
                <h1>All Artists</h1>
                <input type="search" id="artistPageSearch" class="form-input" style="max-width:300px;" placeholder="Filter artists by name...">
            </div>
            <div id="artistsList" class="gallery"><p>Loading artists...</p></div>
        </div>`;

    const listEl = document.getElementById('artistsList');
    const searchEl = document.getElementById('artistPageSearch');

    const render = (items) => {
        listEl.innerHTML = items.length
            ? items.map((a) => {
                const url = `/artist/${encodeURIComponent(a.name)}`;
                return `
                    <a href="${url}" data-nav="${url}" class="post-card" style="padding:16px;">
                        <h3 class="text-primary">${esc(a.name)}</h3>
                        <p class="muted" style="font-size:0.85rem;margin-top:6px;">${esc(a.description || 'No description provided.')}</p>
                    </a>`;
            }).join('')
            : '<p>No artists match your search.</p>';
    };

    try {
        let entry = state.pageCache[key];
        if (!entry?.artists) {
            const artists = await api('/api/artists');
            if (state.urlKey !== key) return;
            entry = state.pageCache[key] = { scrollY: 0, ...state.pageCache[key], artists, query: '' };
        }

        searchEl.value = entry.query || '';
        const filterAndRender = () => {
            const q = searchEl.value.toLowerCase();
            render(q ? entry.artists.filter((a) => a.name.toLowerCase().includes(q)) : entry.artists);
        };

        filterAndRender();
        window.scrollTo(0, entry.scrollY || 0);

        searchEl.addEventListener('input', () => {
            entry.query = searchEl.value;
            filterAndRender();
        });
    } catch {
        listEl.innerHTML = '<p>Error loading artists.</p>';
    }
}

async function renderArtistView(encodedName) {
    window.scrollTo(0, 0);
    const data = await api(`/api/artists/slug/${encodedName}`);
    app.innerHTML = `
        <div class="page-container">
            <h1>Artist: ${esc(data.name)}</h1>
            <p style="margin-top:8px;">${esc(data.description)}</p>
            <h3 style="margin:20px 0 8px;">Aliases</h3>
            <ul style="padding-left:20px;">
                ${data.aliases.map((a) => `<li>${esc(a.aliasName)} (${esc(a.safetyRating)})</li>`).join('')}
            </ul>
            <h3 style="margin:20px 0 8px;">Connected Accounts</h3>
            <div class="gallery" style="padding:0;">
                ${data.accounts.map((acc) => `
                    <a href="/account/${esc(acc.twitterId)}" data-nav="/account/${esc(acc.twitterId)}" class="post-card" style="padding:14px;">
                        <strong class="text-primary">@${esc(acc.screenName)}</strong>
                        <div>${esc(acc.displayName)}</div>
                        <small class="muted" style="margin-top:6px;">Status: ${esc(acc.accountStatus)}</small>
                        <small class="muted">Safety Rating: ${esc(acc.safetyRating)}</small>
                    </a>`).join('')}
            </div>
        </div>`;
}

async function renderAccountView(twitterId, page) {
    if (!state.accountCache[twitterId]) {
        state.accountCache[twitterId] = await api(`/api/accounts/${encodeURIComponent(twitterId)}`);
    }
    const acc = state.accountCache[twitterId];

    app.innerHTML = `
        <div class="account-container">
            <aside class="sidebar" id="sidebar">
                <a href="#" id="viewArtistLink" class="text-primary" style="display:inline-block;margin-bottom:14px;font-weight:700;">← View Artist</a>
                <h2><a href="https://x.com/${encodeURIComponent(acc.screenName)}" target="_blank" rel="noopener">@${esc(acc.screenName)}</a></h2>
                <p style="margin:6px 0 14px;"><strong>${esc(acc.displayName)}</strong></p>
                <p>Safety Rating: ${esc(acc.safetyRating)}</p>
                <p>Status: ${esc(acc.accountStatus)}</p>
                <p>Protected: ${esc(acc.isProtected)}</p>
                <p>Download Status: ${esc(acc.downloadStatus)}</p>
                <div style="margin-top:14px;">
                    <small class="card-date">Twitter ID: ${esc(acc.twitterId)}</small><br>
                    <small class="card-date">Artist ID: ${esc(acc.artistId)}</small>
                </div>
            </aside>
            <div class="main-content">
                <div style="padding:14px 14px 0;">
                    <button type="button" class="btn" id="toggleSidebarBtn">Toggle Sidebar</button>
                </div>
                <div id="gallery" class="gallery"></div>
                <div id="pagination" class="pagination"></div>
            </div>
        </div>`;

    document.getElementById('toggleSidebarBtn').addEventListener('click', () => {
        document.getElementById('sidebar').classList.toggle('hidden');
    });
    document.getElementById('viewArtistLink').addEventListener('click', async (e) => {
        e.preventDefault();
        try {
            const artist = await api(`/api/artists/${encodeURIComponent(acc.artistId)}`);
            if (artist?.name) navigateTo(`/artist/${encodeURIComponent(artist.name)}`);
            else alert('Artist not found.');
        } catch {
            alert('Artist not found.');
        }
    });

    await loadPostsPage(twitterId, page);
}

// --- POST & MEDIA DETAIL ---

function getGridDims(count) {
    const map = [[1, 1], [2, 1], [2, 2], [2, 2], [3, 2], [3, 2], [4, 2], [4, 2], [3, 3]];
    if (count >= 1 && count <= 9) return { cols: map[count - 1][0], rows: map[count - 1][1] };
    if (count <= 12) return { cols: 4, rows: 3 };
    if (count <= 15) return { cols: 5, rows: 3 };
    if (count === 16) return { cols: 4, rows: 4 };
    if (count <= 20) return { cols: 5, rows: 4 };
    const cols = Math.ceil(Math.sqrt(count));
    return { cols, rows: Math.ceil(count / cols) };
}

async function renderPostDetail(postId) {
    window.scrollTo(0, 0);
    const post = await api(`/api/posts/${encodeURIComponent(postId)}`);
    const { cols, rows } = getGridDims(post.media.length);

    app.innerHTML = `
        <div class="detail-view">
            <div class="detail-content" data-count="${post.media.length}" style="--grid-cols:${cols};--grid-rows:${rows};">
                ${post.media.map((m) => `
                    <div class="detail-media-wrapper">
                        ${m.mediaType.includes('mp4')
        ? `<video src="${mediaSrc(m)}" controls></video>`
        : `<img src="${mediaSrc(m)}" data-nav="/media/${esc(m.id)}" alt="">`}
                    </div>`).join('')}
            </div>
            <div class="detail-footer">
                <div class="detail-footer-inner">
                    <div style="flex:1 1 260px;min-width:0;">
                        <div style="margin-bottom:8px;">
                            <a href="/account/${esc(post.twitterId)}" data-nav="/account/${esc(post.twitterId)}" class="text-primary" style="font-size:1.05rem;font-weight:700;">← View Account</a>
                        </div>
                        <div class="detail-meta">
                            <span>Post ID: ${esc(post.postId)}</span><span>•</span>
                            <span>${new Date(post.postDate * 1000).toLocaleString()}</span>
                        </div>
                        <div class="detail-text">${esc(post.postText) || '&nbsp;'}</div>
                        <a href="https://x.com/i/status/${encodeURIComponent(post.postId)}" target="_blank" rel="noopener" class="text-primary" style="font-size:0.85rem;">Original Twitter Post ↗</a>
                    </div>
                    <div class="controls-col">
                        <small>Post Rating:</small>
                        ${ratingControls(post.postId, 'post', post.contentRating, post.safetyRating)}
                    </div>
                </div>
            </div>
        </div>`;
}

async function renderMediaDetail(mediaId) {
    window.scrollTo(0, 0);
    const m = await api(`/api/media/${encodeURIComponent(mediaId)}`);

    app.innerHTML = `
        <div class="detail-view">
            <div class="detail-content">
                <div class="detail-media-wrapper">
                    ${m.mediaType.includes('mp4') ? `<video src="${mediaSrc(m)}" controls></video>` : `<img src="${mediaSrc(m)}" alt="">`}
                </div>
            </div>
            <div class="detail-footer">
                <div class="detail-footer-inner">
                    <div style="flex:0 1 240px;min-width:0;">
                        <div style="margin-bottom:6px;">
                            <a href="/post/${esc(m.postId)}" data-nav="/post/${esc(m.postId)}" class="text-primary" style="font-size:1rem;font-weight:700;">← View Post</a>
                        </div>
                        <div class="detail-meta">
                            <span>Media ID: ${esc(m.id)}</span><span>•</span><span>${esc(m.mediaType)}</span>
                        </div>
                    </div>
                    <div style="flex:1 1 280px;display:flex;justify-content:center;">
                        ${canWrite() ? `
                            <form id="captionForm" class="caption-editor">
                                <textarea id="captionInput" class="form-input" rows="2" placeholder="Enter media caption...">${esc(m.caption)}</textarea>
                                <button type="submit" class="btn btn-primary">Save Caption</button>
                            </form>` : `<div class="detail-text" style="color:#ccc;">${esc(m.caption)}</div>`}
                    </div>
                    <div class="controls-col">
                        <small>Media Rating:</small>
                        ${ratingControls(m.id, 'media', m.contentRating, m.safetyRating)}
                    </div>
                </div>
            </div>
        </div>`;

    document.getElementById('captionForm')?.addEventListener('submit', async (e) => {
        e.preventDefault();
        try {
            await api(`/api/media/${encodeURIComponent(m.id)}`, {
                method: 'PATCH',
                body: { caption: document.getElementById('captionInput').value }
            });
            alert('Caption updated!');
        } catch (err) {
            alert(`Failed to update caption: ${err.message}`);
        }
    });
}

// --- USER PROFILE ---

async function renderProfileView() {
    if (!state.user.loggedIn) return navigateTo('/');
    window.scrollTo(0, 0);

    app.innerHTML = `
        <div class="page-container" style="max-width:600px;">
            <div class="page-header">
                <h1>My Account</h1>
                <span class="muted">Role: <strong style="color:var(--accent);">${esc(state.user.role)}</strong></span>
            </div>
            <form id="profileForm" class="admin-card">
                <h3>Profile Details</h3>
                <div class="form-group">
                    <label for="meUsername">Username</label>
                    <input type="text" id="meUsername" class="form-input" placeholder="Display name and login name">
                </div>
                <div class="form-group">
                    <label for="meEmail">Email (Optional)</label>
                    <input type="email" id="meEmail" class="form-input" placeholder="Set this in case you need to be contacted">
                </div>
                <div class="form-group">
                    <label for="mePassword">New Password</label>
                    <input type="password" id="mePassword" class="form-input" placeholder="Leave blank to keep current password">
                </div>
                <div class="form-group">
                    <label for="meAbout">About Me</label>
                    <textarea id="meAbout" class="form-input" rows="4" placeholder="Info about you (external sites, names, etc)"></textarea>
                </div>
                <div style="display:flex;gap:10px;flex-wrap:wrap;">
                    <button type="submit" class="btn btn-primary" style="flex:1;">Save Changes</button>
                    <button type="button" id="deleteMeBtn" class="btn btn-danger">Delete Account</button>
                </div>
            </form>
        </div>`;

    try {
        const me = await api('/api/me');
        document.getElementById('meUsername').value = me.username || '';
        document.getElementById('meEmail').value = me.email || '';
        document.getElementById('meAbout').value = me.aboutMe || '';
    } catch (err) {
        console.error(err);
    }

    document.getElementById('profileForm').addEventListener('submit', async (e) => {
        e.preventDefault();
        const body = {
            username: document.getElementById('meUsername').value,
            email: document.getElementById('meEmail').value,
            aboutMe: document.getElementById('meAbout').value
        };
        const pw = document.getElementById('mePassword').value;
        if (pw) body.password = pw;

        try {
            const data = await api('/api/me', { method: 'PATCH', body });
            alert('Profile updated successfully!');
            state.user.username = data.username;
            renderAuth();
            document.getElementById('mePassword').value = '';
        } catch (err) {
            alert(err.message);
        }
    });

    document.getElementById('deleteMeBtn').addEventListener('click', async () => {
        if (!confirm('Are you completely sure you want to delete your account? This action cannot be undone.')) return;
        if (prompt("Type 'DELETE' to confirm account termination:") !== 'DELETE') return alert('Account deletion cancelled.');
        try {
            await api('/api/me', { method: 'DELETE' });
            alert('Account deleted.');
            location.href = '/';
        } catch (err) {
            alert(err.message);
        }
    });
}

// --- ADMIN PANEL ---

function renderAdminView() {
    if (!canExecute()) return navigateTo('/');
    window.scrollTo(0, 0);

    const runAdmin = async (method, url, body) => {
        try {
            const data = await api(url, { method, body });
            alert(`Success: ${data.message || JSON.stringify(data)}`);
        } catch (err) {
            alert(`Error: ${err.message}`);
        }
    };

    const val = (id) => document.getElementById(id).value;

    const tasks = [
        {
            tags: 'add account new create',
            title: 'Add Account',
            html: `
                <input type="text" id="addAccHandle" class="form-input" placeholder="Twitter Handle (no @)">
                <input type="text" id="addAccArtist" class="form-input" placeholder="Artist Name">
                <label class="admin-label"><input type="checkbox" id="addAccDownload" checked> Enable Downloads</label>
                <select id="addAccSafety"><option value="" disabled selected>Safety Rating</option>${ratingOptions('Safety', 'Safe')}</select>
                <button type="button" class="btn btn-primary" data-task-btn="addAccount">Submit</button>`,
            action: () => runAdmin('POST', '/api/accounts', {
                handle: val('addAccHandle'),
                artist: val('addAccArtist'),
                download: document.getElementById('addAccDownload').checked,
                safety: val('addAccSafety')
            })
        },
        {
            tags: 'edit update modify account',
            title: 'Edit Account',
            html: `
                <input type="text" id="editAccHandle" class="form-input" placeholder="Target Twitter Handle (Req)">
                <input type="text" id="editAccDisplay" class="form-input" placeholder="New Display Name">
                <select id="editAccStatus"><option value="">-- No Change (Account Status) --</option><option>Active</option><option>Deleted</option><option>Suspended</option></select>
                <select id="editAccProtected"><option value="">-- No Change (Protected) --</option><option value="true">True</option><option value="false">False</option></select>
                <select id="editAccDownload"><option value="">-- No Change (Download) --</option><option value="true">True</option><option value="false">False</option></select>
                <select id="editAccSafety"><option value="">-- No Change (Safety) --</option>${ratingOptions('Safety', '')}</select>
                <button type="button" class="btn btn-primary" data-task-btn="editAccount">Submit</button>`,
            action: () => {
                const handle = val('editAccHandle');
                if (!handle) return alert('Target handle required.');
                const body = {};
                if (val('editAccDisplay')) body.displayName = val('editAccDisplay');
                if (val('editAccStatus')) body.accountStatus = val('editAccStatus');
                if (val('editAccProtected') !== '') body.isProtected = val('editAccProtected') === 'true';
                if (val('editAccDownload') !== '') body.downloadStatus = val('editAccDownload') === 'true';
                if (val('editAccSafety')) body.safetyRating = val('editAccSafety');
                runAdmin('PATCH', `/api/accounts/${encodeURIComponent(handle)}`, body);
            }
        },
        {
            tags: 'delete remove account',
            title: 'Delete Account',
            html: `
                <input type="text" id="delAccHandle" class="form-input" placeholder="Twitter Handle">
                <button type="button" class="btn btn-primary" data-task-btn="delAccount">Submit</button>`,
            action: () => runAdmin('DELETE', `/api/accounts/${encodeURIComponent(val('delAccHandle'))}`)
        },
        {
            tags: 'add new alias name',
            title: 'Add Alias',
            html: `
                <input type="text" id="aliasArtist" class="form-input" placeholder="Existing Artist Name">
                <input type="text" id="aliasName" class="form-input" placeholder="New Alias Name">
                <select id="aliasSafety">${ratingOptions('Safety', 'Safe')}</select>
                <button type="button" class="btn btn-primary" data-task-btn="addAlias">Submit</button>`,
            action: () => runAdmin('POST', `/api/artists/${encodeURIComponent(val('aliasArtist'))}/aliases`, {
                aliasName: val('aliasName'),
                safetyRating: val('aliasSafety')
            })
        },
        {
            tags: 'edit update modify artist description text',
            title: 'Edit Artist Description',
            html: `
                <input type="text" id="descArtist" class="form-input" placeholder="Artist Name">
                <textarea id="descText" class="form-input" rows="3" placeholder="New Description"></textarea>
                <button type="button" class="btn btn-primary" data-task-btn="editDesc">Submit</button>`,
            action: () => runAdmin('PATCH', `/api/artists/${encodeURIComponent(val('descArtist'))}`, {
                description: val('descText')
            })
        },
        {
            tags: 'scrape fetch update download from post',
            title: 'Scrape From Post',
            html: `
                <input type="text" id="scrapePostId" class="form-input" placeholder="Post ID (e.g. 1876543210)">
                <button type="button" class="btn btn-primary" data-task-btn="scrape">Submit</button>`,
            action: () => runAdmin('POST', '/api/tasks/scrape', { postId: val('scrapePostId') })
        },
        {
            tags: 'download fetch specific post url',
            title: 'Download Post',
            html: `
                <input type="text" id="dlPostUrl" class="form-input" placeholder="Post URL">
                <select id="dlPostContent"><option value="" disabled selected>Content Rating</option>${ratingOptions('Content', '')}</select>
                <select id="dlPostSafety"><option value="" disabled selected>Safety Rating</option>${ratingOptions('Safety', '')}</select>
                <button type="button" class="btn btn-primary" data-task-btn="dlPost">Submit</button>`,
            action: () => runAdmin('POST', '/api/tasks/download', {
                url: val('dlPostUrl'),
                contentRating: val('dlPostContent'),
                safetyRating: val('dlPostSafety')
            })
        },
        {
            tags: 'bot api token generate revoke view user',
            title: 'Manage Bot Tokens',
            html: `
                <input type="number" id="botTokenUserId" class="form-input" placeholder="User ID">
                <div style="display:flex;gap:6px;">
                    <button type="button" class="btn btn-primary" style="flex:1;" data-token-act="GET">View</button>
                    <button type="button" class="btn btn-primary" style="flex:1;" data-token-act="POST">Generate</button>
                    <button type="button" class="btn btn-danger" style="flex:1;" data-token-act="DELETE">Revoke</button>
                </div>`
        }
    ];

    app.innerHTML = `
        <div class="page-container">
            <div class="page-header">
                <h1>Admin Control Panel</h1>
                <div style="display:flex;gap:8px;flex-wrap:wrap;">
                    <button type="button" class="btn btn-primary" data-nav="/admin/keys">Manage Invite Keys &rarr;</button>
                    <button type="button" class="btn btn-primary" data-nav="/admin/users">Manage Users &rarr;</button>
                </div>
            </div>
            <input type="search" id="adminTaskFilter" class="form-input" style="max-width:400px;margin-bottom:20px;" placeholder="Filter admin tasks by name...">
            <div class="admin-tasks" id="adminTasksContainer">
                ${tasks.map((t) => `<div class="admin-card" data-tags="${t.tags}"><h3>${t.title}</h3>${t.html}</div>`).join('')}
            </div>
        </div>`;

    const actionMap = {
        addAccount: tasks[0].action,
        editAccount: tasks[1].action,
        delAccount: tasks[2].action,
        addAlias: tasks[3].action,
        editDesc: tasks[4].action,
        scrape: tasks[5].action,
        dlPost: tasks[6].action
    };

    document.getElementById('adminTaskFilter').addEventListener('input', (e) => {
        const term = e.target.value.toLowerCase();
        document.querySelectorAll('.admin-card').forEach((card) => {
            card.classList.toggle('hidden', !card.dataset.tags.includes(term));
        });
    });

    document.getElementById('adminTasksContainer').addEventListener('click', async (e) => {
        const taskBtn = e.target.closest('[data-task-btn]');
        if (taskBtn) return actionMap[taskBtn.dataset.taskBtn]?.();

        const tokenBtn = e.target.closest('[data-token-act]');
        if (!tokenBtn) return;
        const userId = val('botTokenUserId');
        if (!userId) return alert('Please enter a User ID.');
        const act = tokenBtn.dataset.tokenAct;
        if (act === 'POST' && !confirm(`Generate a new bot token for User ID ${userId}? Any existing token will be overwritten.`)) return;
        if (act === 'DELETE' && !confirm(`Revoke the bot token for User ID ${userId}?`)) return;

        try {
            const data = await api(`/api/users/${encodeURIComponent(userId)}/token`, { method: act });
            if (act === 'GET') prompt(`Active Bot Token for User ${userId}:`, data.token);
            else if (act === 'POST') prompt(`New Bot Token generated for User ${userId}. Copy it now:`, data.token);
            else alert(`Bot token revoked for User ${userId}.`);
        } catch (err) {
            alert(err.message);
        }
    });
}

// --- ADMIN KEYS ---

const toEpoch = (dtVal) => dtVal ? Math.floor(new Date(dtVal).getTime() / 1000) : -1;
const toLocalInput = (epoch) => {
    if (epoch === -1) return '';
    const d = new Date(epoch * 1000);
    d.setMinutes(d.getMinutes() - d.getTimezoneOffset());
    return d.toISOString().slice(0, 16);
};

async function renderAdminKeysView(page) {
    if (!canExecute()) return navigateTo('/');
    window.scrollTo(0, 0);

    app.innerHTML = `
        <div class="page-container">
            <div class="page-header">
                <h1>Manage Invite Keys</h1>
                <button type="button" class="btn" data-nav="/admin">&larr; Back to Admin</button>
            </div>
            <form id="newKeyForm" class="key-toolbar">
                <strong>Create New Key:</strong>
                <select id="newKeyRole" style="width:auto;">
                    <option value="Read">Read Role</option>
                    <option value="Write">Write Role</option>
                    <option value="Execute">Execute Role</option>
                </select>
                <label style="display:flex;align-items:center;gap:6px;font-size:0.85rem;">
                    Max Uses: <input type="number" id="newKeyUses" class="form-input" style="width:90px;" value="-1">
                </label>
                <label style="display:flex;align-items:center;gap:6px;font-size:0.85rem;">
                    Expires: <input type="datetime-local" id="newKeyExpires" class="form-input" style="width:auto;">
                </label>
                <button type="submit" class="btn btn-primary">Generate</button>
            </form>
            <div class="table-wrap">
                <table class="admin-table">
                    <thead>
                        <tr><th>Key</th><th>Role</th><th>Uses (Used / Max)</th><th>Expires (Local)</th><th>Creator</th><th>Created</th><th>Actions</th></tr>
                    </thead>
                    <tbody id="keysTableBody"><tr><td colspan="7">Loading keys...</td></tr></tbody>
                </table>
            </div>
            <div id="keysPagination" class="pagination"></div>
        </div>`;

    document.getElementById('newKeyForm').addEventListener('submit', async (e) => {
        e.preventDefault();
        try {
            await api('/api/keys', {
                method: 'POST',
                body: {
                    role: document.getElementById('newKeyRole').value,
                    maxUses: parseInt(document.getElementById('newKeyUses').value, 10) || -1,
                    expiresAt: toEpoch(document.getElementById('newKeyExpires').value)
                }
            });
            navigateTo('/admin/keys?page=1');
        } catch (err) {
            alert(err.message);
        }
    });

    await loadAdminKeys(page);
}

async function loadAdminKeys(page) {
    const tbody = document.getElementById('keysTableBody');
    try {
        const keys = await api(`/api/keys?page=${page}`);
        tbody.innerHTML = keys.length ? keys.map((k) => `
            <tr data-key-id="${k.id}">
                <td style="font-family:monospace;font-size:1.05rem;color:var(--primary);">${esc(k.inviteKey)}</td>
                <td>
                    <select class="k-role" style="min-width:95px;">
                        ${['Read', 'Write', 'Execute'].map((r) => `<option value="${r}" ${k.grantRole === r ? 'selected' : ''}>${r}</option>`).join('')}
                    </select>
                </td>
                <td>
                    <div style="display:flex;align-items:center;gap:6px;">
                        <span style="white-space:nowrap;">${k.timesUsed} /</span>
                        <input type="number" class="form-input k-uses" style="width:72px;" value="${k.maxUses}">
                    </div>
                </td>
                <td><input type="datetime-local" class="form-input k-expires" value="${toLocalInput(k.expiresAt)}"></td>
                <td class="muted">${k.createdByUserId === 0 ? 'System' : esc(k.createdByUserId)}</td>
                <td class="muted" style="font-size:0.82rem;">${new Date(k.creationDate * 1000).toLocaleString()}</td>
                <td>
                    <div style="display:flex;flex-direction:column;gap:4px;">
                        <button type="button" class="btn btn-success k-save">Save</button>
                        <button type="button" class="btn btn-danger k-del">Delete</button>
                    </div>
                </td>
            </tr>`).join('') : '<tr><td colspan="7" style="text-align:center;">No keys found on this page.</td></tr>';

        tbody.onclick = async (e) => {
            const row = e.target.closest('tr[data-key-id]');
            if (!row) return;
            const id = row.dataset.keyId;
            if (e.target.classList.contains('k-save')) {
                try {
                    await api(`/api/keys/${id}`, {
                        method: 'PATCH',
                        body: {
                            role: row.querySelector('.k-role').value,
                            maxUses: parseInt(row.querySelector('.k-uses').value, 10),
                            expiresAt: toEpoch(row.querySelector('.k-expires').value)
                        }
                    });
                    loadAdminKeys(page);
                } catch (err) { alert(err.message); }
            } else if (e.target.classList.contains('k-del')) {
                if (!confirm('Are you sure you want to permanently delete this key?')) return;
                try {
                    await api(`/api/keys/${id}`, { method: 'DELETE' });
                    loadAdminKeys(page);
                } catch (err) { alert(err.message); }
            }
        };

        document.getElementById('keysPagination').innerHTML = `
            <button type="button" class="page-btn" ${page <= 1 ? 'disabled' : ''} data-nav="/admin/keys?page=${page - 1}">Previous</button>
            <span class="pagination-text">Page ${page}</span>
            <button type="button" class="page-btn" ${keys.length < ADMIN_LIMIT ? 'disabled' : ''} data-nav="/admin/keys?page=${page + 1}">Next</button>
        `;
    } catch (err) {
        tbody.innerHTML = `<tr><td colspan="7">Failed to fetch keys: ${esc(err.message)}</td></tr>`;
    }
}

// --- ADMIN USERS ---

async function renderAdminUsersView(page) {
    if (!canExecute()) return navigateTo('/');
    window.scrollTo(0, 0);

    app.innerHTML = `
        <div class="page-container">
            <div class="page-header">
                <h1>Manage Users</h1>
                <button type="button" class="btn" data-nav="/admin">&larr; Back to Admin</button>
            </div>
            <div class="table-wrap">
                <table class="admin-table">
                    <thead>
                        <tr><th>ID / Username</th><th>Role</th><th>Banned</th><th>Admin Note</th><th>Joined (Key Used)</th><th>Actions</th></tr>
                    </thead>
                    <tbody id="usersTableBody"><tr><td colspan="6">Loading users...</td></tr></tbody>
                </table>
            </div>
            <div id="usersPagination" class="pagination"></div>
        </div>`;

    await loadAdminUsers(page);
}

async function loadAdminUsers(page) {
    const tbody = document.getElementById('usersTableBody');
    try {
        const users = await api(`/api/users?page=${page}`);
        tbody.innerHTML = users.length ? users.map((u) => `
            <tr data-user-id="${u.id}">
                <td>
                    <strong class="text-primary">${esc(u.username)}</strong><br>
                    <small class="muted">ID: ${esc(u.id)}</small>
                </td>
                <td>
                    <select class="u-role" style="min-width:95px;">
                        ${['Read', 'Write', 'Execute'].map((r) => `<option value="${r}" ${u.role === r ? 'selected' : ''}>${r}</option>`).join('')}
                    </select>
                </td>
                <td>
                    <select class="u-banned" style="min-width:85px;background:${u.banned ? '#421111' : 'var(--input)'};">
                        <option value="false" ${!u.banned ? 'selected' : ''}>False</option>
                        <option value="true" ${u.banned ? 'selected' : ''}>TRUE</option>
                    </select>
                </td>
                <td><input type="text" class="form-input u-note" style="min-width:150px;" value="${esc(u.note)}" placeholder="Internal note..."></td>
                <td style="font-size:0.85rem;">
                    ${new Date(u.creationDate).toLocaleDateString()}
                    ${u.inviteKeyUsed ? `<br><small class="muted">Key: ${esc(u.inviteKeyUsed)}</small>` : ''}
                </td>
                <td><button type="button" class="btn btn-success btn-block u-save">Save</button></td>
            </tr>`).join('') : '<tr><td colspan="6" style="text-align:center;">No users found.</td></tr>';

        tbody.onclick = async (e) => {
            if (!e.target.classList.contains('u-save')) return;
            const row = e.target.closest('tr[data-user-id]');
            const id = Number(row.dataset.userId);
            const role = row.querySelector('.u-role').value;
            const banned = row.querySelector('.u-banned').value === 'true';
            const note = row.querySelector('.u-note').value;

            if (state.user.id && id === state.user.id && role !== 'Execute') {
                if (!confirm('WARNING: You are about to remove your own Execute permissions! Are you sure?')) return;
            }

            try {
                await api(`/api/users/${id}`, { method: 'PATCH', body: { role, banned, note } });
                e.target.textContent = 'Saved!';
                setTimeout(() => loadAdminUsers(page), 700);
            } catch (err) {
                alert(err.message);
            }
        };

        document.getElementById('usersPagination').innerHTML = `
            <button type="button" class="page-btn" ${page <= 1 ? 'disabled' : ''} data-nav="/admin/users?page=${page - 1}">Previous</button>
            <span class="pagination-text">Page ${page}</span>
            <button type="button" class="page-btn" ${users.length < ADMIN_LIMIT ? 'disabled' : ''} data-nav="/admin/users?page=${page + 1}">Next</button>
        `;
    } catch (err) {
        tbody.innerHTML = `<tr><td colspan="6">Failed to fetch users: ${esc(err.message)}</td></tr>`;
    }
}

// --- SEARCH & REVERSE IMAGE SEARCH ---

searchBar.addEventListener('input', () => {
    clearTimeout(state.searchTimer);
    const q = searchBar.value.trim();
    if (q.length < 2) return searchResults.classList.add('hidden');
    state.searchTimer = setTimeout(async () => {
        try {
            const [artists, accounts] = await Promise.all([
                api(`/api/artists?q=${encodeURIComponent(q)}`),
                api(`/api/accounts?q=${encodeURIComponent(q)}`)
            ]);
            if (!artists.length && !accounts.length) {
                searchResults.innerHTML = '<div class="search-item">No results found</div>';
            } else {
                searchResults.innerHTML = `
                    ${artists.length ? `<div class="search-header">Artists</div>${artists.map((a) => `
                        <div class="search-item" data-search-nav="/artist/${encodeURIComponent(a.name)}">${esc(a.name)}</div>`).join('')}` : ''}
                    ${accounts.length ? `<div class="search-header">Accounts</div>${accounts.map((a) => `
                        <div class="search-item" data-search-nav="/account/${encodeURIComponent(a.twitterId)}">
                            <div>@${esc(a.screenName)}</div><small>${esc(a.displayName)}</small>
                        </div>`).join('')}` : ''}
                `;
            }
            searchResults.classList.remove('hidden');
        } catch (err) {
            console.error('Search failed', err);
        }
    }, 300);
});

imageSearchInput.addEventListener('change', async (e) => {
    const file = e.target.files[0];
    imageSearchInput.value = '';
    if (!file) return;

    const threshold = prompt('Enter similarity threshold (0-10). 0 is exact, 10 is loose.', '5') || '5';
    const formData = new FormData();
    formData.append('image', file);

    app.innerHTML = '<div class="page-container"><h1>Search Results</h1><div class="gallery" id="gallery"><p style="padding:14px;">Searching...</p></div></div>';
    try {
        const matches = await api(`/api/search/image?threshold=${encodeURIComponent(threshold)}`, { method: 'POST', raw: formData });
        const gallery = document.getElementById('gallery');
        gallery.innerHTML = matches.length ? matches.map(({ media: m, distance }) => `
            <a href="/post/${esc(m.postId)}" data-nav="/post/${esc(m.postId)}" class="post-card">
                <div class="card-media-grid">
                    <div class="card-media-item">
                        <img src="${thumbSrc(m)}" loading="lazy" alt="">
                        <div class="card-overlay">Match Distance: ${esc(distance)}</div>
                    </div>
                </div>
                <div class="card-footer">
                    <small class="card-date">Media ID: ${esc(m.id)}</small>
                    <small class="card-date">Rating: ${esc(m.contentRating)} / ${esc(m.safetyRating)}</small>
                </div>
            </a>`).join('') : '<p style="padding:14px;">No similar images found within that threshold.</p>';
    } catch (err) {
        alert(`Search failed: ${err.message}`);
    }
});

// --- GLOBAL EVENT DELEGATION ---

document.addEventListener('click', async (e) => {
    // Modal controls
    if (e.target.id === 'openAuthBtn') return openAuthModal('login');
    if (e.target.id === 'closeAuthBtn' || e.target === authModal) return closeAuthModal();
    if (e.target.id === 'toRegisterLink') { e.preventDefault(); return openAuthModal('register'); }
    if (e.target.id === 'toLoginLink') { e.preventDefault(); return openAuthModal('login'); }
    if (e.target.id === 'logoutBtn') {
        await api('/api/logout', { method: 'POST' }).catch(() => {});
        location.href = '/';
        return;
    }

    // Header actions
    if (e.target.id === 'imgSearchBtn') return imageSearchInput.click();
    if (e.target.id === 'filterBtn') return filterDropdown.classList.toggle('hidden');
    if (e.target.id === 'applyFiltersBtn') {
        state.filters = {
            sort: document.getElementById('sortSelect').value,
            content: [...document.querySelectorAll('.content-filter:checked')].map((c) => c.value),
            safety: [...document.querySelectorAll('.safety-filter:checked')].map((c) => c.value)
        };
        localStorage.setItem('sandstar_filters', JSON.stringify(state.filters));
        state.pageCache = {};
        filterDropdown.classList.add('hidden');
        return router();
    }

    // Search result navigation
    const searchItem = e.target.closest('[data-search-nav]');
    if (searchItem) {
        searchResults.classList.add('hidden');
        searchBar.value = '';
        return navigateTo(searchItem.dataset.searchNav);
    }

    // Close dropdowns on outside click
    if (!e.target.closest('.search-wrap')) searchResults.classList.add('hidden');
    if (!e.target.closest('.dropdown-wrap')) filterDropdown.classList.add('hidden');

    // SPA links & buttons
    const navEl = e.target.closest('[data-nav]');
    if (navEl && (navEl.tagName !== 'A' || isPlainClick(e))) {
        e.preventDefault();
        return navigateTo(navEl.dataset.nav);
    }

    // Post card click (ignore selects, links, videos)
    const card = e.target.closest('[data-card-nav]');
    if (card && !e.target.closest('select, a, video') && isPlainClick(e)) {
        navigateTo(card.dataset.cardNav);
    }
});

document.addEventListener('change', (e) => {
    const sel = e.target.closest('.rating-select');
    if (sel) updateRating(sel.dataset.id, sel.dataset.target, sel.dataset.kind, sel.value);
});

window.addEventListener('popstate', () => {
    saveScroll();
    state.urlKey = location.pathname + location.search;
    router();
});

// --- INIT ---

async function initApp() {
    const [userData, configData] = await Promise.all([
        api('/api/auth/me').catch(() => null),
        api('/api/config').catch(() => null)
    ]);

    if (userData?.success) {
        state.user = { loggedIn: true, id: userData.id ?? null, username: userData.username, role: userData.role };
    }
    if (configData) {
        state.ratings.content = [...configData.content, 'Waiting'];
        state.ratings.safety = [...configData.safety, 'Waiting'];
    }

    try {
        const saved = JSON.parse(localStorage.getItem('sandstar_filters') || 'null');
        state.filters = saved
            ? { ...state.filters, ...saved }
            : canExecute() ? { content: [], safety: [], sort: 'newest' } : { content: ['KF'], safety: ['Safe'], sort: 'newest' };
    } catch {
        state.filters = canExecute() ? { content: [], safety: [], sort: 'newest' } : { content: ['KF'], safety: ['Safe'], sort: 'newest' };
    }

    renderAuth();
    renderFilterMenu();
    router();
}

initApp();