package katworks.web;

import io.github.yuvraj0028.models.HashType;
import io.github.yuvraj0028.service.ImageSimilarityService;
import io.javalin.Javalin;
import io.javalin.config.SizeUnit;
import io.javalin.http.*;
import io.javalin.http.staticfiles.Location;
import katworks.database.DatabaseHandler;
import katworks.impl.*;
import katworks.twitter.TwitterScraper;
import katworks.util.ExtractPostId;
import org.mindrot.jbcrypt.BCrypt;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.Stream;

import static katworks.Main.config;
import static katworks.Main.webServer;

public class WebServer {
    private static class PendingRating {
        String content;
        String safety;
    }

    private static final SecureRandom secureRandom = new SecureRandom();

    private static final Map<String, PendingRating> pendingPostRatings = new ConcurrentHashMap<>();
    private static final Map<String, ScheduledFuture<?>> postRatingTimers = new ConcurrentHashMap<>();

    private static final Map<Integer, PendingRating> pendingMediaRatings = new ConcurrentHashMap<>();
    private static final Map<Integer, ScheduledFuture<?>> mediaRatingTimers = new ConcurrentHashMap<>();

    private static final ScheduledExecutorService ratingScheduler = Executors.newSingleThreadScheduledExecutor();

    //html sanitization helper
    public static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String generateSessionToken() {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    private static final Map<String, byte[]> thumbnailCache = Collections.synchronizedMap(
            new LinkedHashMap<String, byte[]>(500, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > 500;
                }
            }
    );

    //helpers for debouncing post and media ratings. 2 second delay to collect ratings and executed afterward.
    private static void queuePostRating(String postId, String content, String safety) {
        pendingPostRatings.compute(postId, (id, existing) -> {
            if (existing == null) existing = new PendingRating();
            if (content != null) existing.content = content;
            if (safety != null) existing.safety = safety;
            return existing;
        });

        ScheduledFuture<?> oldTimer = postRatingTimers.get(postId);
        if (oldTimer != null) {
            oldTimer.cancel(false);
        }

        ScheduledFuture<?> newTimer = ratingScheduler.schedule(() -> flushPostRating(postId), 2, TimeUnit.SECONDS);
        postRatingTimers.put(postId, newTimer);
    }

    private static void flushPostRating(String postId) {
        try {
            PendingRating data = pendingPostRatings.remove(postId);
            postRatingTimers.remove(postId);
            if (data != null) {
                DatabaseHandler.setPostRatings(postId, data.content, data.safety);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static void queueMediaRating(int mediaId, String content, String safety) {
        pendingMediaRatings.compute(mediaId, (id, existing) -> {
            if (existing == null) existing = new PendingRating();
            if (content != null) existing.content = content;
            if (safety != null) existing.safety = safety;
            return existing;
        });

        ScheduledFuture<?> oldTimer = mediaRatingTimers.get(mediaId);
        if (oldTimer != null) {
            oldTimer.cancel(false);
        }

        ScheduledFuture<?> newTimer = ratingScheduler.schedule(() -> flushMediaRating(mediaId), 2, TimeUnit.SECONDS);
        mediaRatingTimers.put(mediaId, newTimer);
    }

    private static void flushMediaRating(int mediaId) {
        try {
            PendingRating data = pendingMediaRatings.remove(mediaId);
            mediaRatingTimers.remove(mediaId);
            if (data != null) {
                DatabaseHandler.setMediaRatings(mediaId, data.content, data.safety);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void start() {
        webServer = Javalin.create(figgy -> {
            figgy.startup.showJavalinBanner = false;
            figgy.startup.startupWatcherEnabled = true;
            figgy.staticFiles.add("public/", Location.EXTERNAL);
            figgy.staticFiles.add(staticFiles -> {
                staticFiles.directory = config.imageDownloadPath;
                staticFiles.location = Location.EXTERNAL;
                staticFiles.hostedPath = "/images";
            });
            figgy.jetty.multipartConfig.maxFileSize(10, SizeUnit.MB);

            // ==========================================
            // 1. GLOBAL AUTHENTICATION & RBAC FILTER
            // ==========================================
            figgy.routes.before("/api/*", ctx -> {
                String method = ctx.method().name();
                String path = ctx.path();

                // 1. Identify explicitly public routes
                boolean isAuthRoute = path.startsWith("/api/auth") || path.equals("/api/login") || path.equals("/api/logout") || path.equals("/api/search/image");
                boolean isPublicDataGet = method.equals("GET") && (
                        path.startsWith("/api/posts") ||
                                path.startsWith("/api/accounts") ||
                                path.startsWith("/api/artists") ||
                                path.startsWith("/api/media") ||
                                path.startsWith("/api/v1/statuses/") ||
                                path.startsWith("/users/") ||
                                path.equals("/api/config")
                );

                // 2. Extract Token from Cookie or Bearer Header
                String token = ctx.cookie("SESSION_ID");
                if (token == null) {
                    String authHeader = ctx.header("Authorization");
                    if (authHeader != null && authHeader.startsWith("Bearer ")) {
                        token = authHeader.substring(7).trim();
                    }
                }

                // 3. Attempt to retrieve user from DB if token exists
                ArchiveUser session = null;
                if (token != null) {
                    session = DatabaseHandler.getSessionByToken(token);
                }

                // 4. Attach session to the context so handlers (like /api/me) can use it
                if (session != null) {
                    ctx.attribute("userSession", session);
                }

                // 5. If route is public, stop the interceptor here and allow access
                if (isAuthRoute || isPublicDataGet) {
                    return;
                }

                // 6. PROTECTED ROUTES: Enforce login requirement
                if (session == null) {
                    throw new UnauthorizedResponse("Unauthorized: Missing, invalid, or expired token.");
                }

                // 7. RBAC Authorization for protected routes
                int userLevel = switch (session.role) {
                    case "Execute" -> 3;
                    case "Write"  -> 2;
                    default      -> 1; // "Read" or unknown
                };

                // Admin endpoints
                if (path.startsWith("/api/accounts") || path.startsWith("/api/tasks") || path.startsWith("/api/artists") ||
                        path.startsWith("/api/keys") || path.startsWith("/api/users")) {
                    if (userLevel < 3) {
                        throw new ForbiddenResponse("Forbidden: Execute access required.");
                    }
                }
                // Editor endpoints
                else if (path.startsWith("/api/media") || path.startsWith("/api/posts")) {
                    if (userLevel < 2) {
                        throw new ForbiddenResponse("Forbidden: Editor access required.");
                    }
                }
            });

            // ==========================================
            // 2. PUBLIC DATA ROUTES (Unauthenticated)
            // ==========================================
            figgy.routes.get("/api/config", ctx -> {
                List<String> safetyRatings = new ArrayList<>(config.safetyRatings);
                List<String> contentRatings = new ArrayList<>(config.contentRatings);
                safetyRatings.remove("Waiting");
                contentRatings.remove("Waiting");
                ctx.json(Map.of("safety", safetyRatings, "content", contentRatings));
            });

            figgy.routes.get("/api/posts", ctx -> {
                int limit = ctx.queryParamAsClass("limit", Integer.class).getOrDefault(20);
                int offset = ctx.queryParamAsClass("offset", Integer.class).getOrDefault(0);
                List<String> contentFilters = ctx.queryParams("content"); // Changed from 'c'
                List<String> safetyFilters = ctx.queryParams("safety");   // Changed from 's'
                String sort = ctx.queryParam("sort");
                ctx.json(DatabaseHandler.getGlobalPostsPaged(limit, offset, contentFilters, safetyFilters, sort));
            });

            figgy.routes.get("/api/posts/{id}", ctx -> {
                TwitterPost post = DatabaseHandler.getPostDetails(ctx.pathParam("id"));
                if (post != null) {
                    ctx.json(post);
                } else {
                    //TODO: make all not found content return 404
                    ctx.status(404).result("Not found.");
                }
            });

            figgy.routes.get("/api/accounts", ctx -> {
                String q = ctx.queryParam("q");
                String status = ctx.queryParam("status");

                if (q != null && !q.isEmpty()) ctx.json(DatabaseHandler.searchAccounts(q));
                else if ("Active".equalsIgnoreCase(status)) ctx.json(DatabaseHandler.getActiveAccounts());
                else ctx.json(DatabaseHandler.getAllAccounts());
            });

            figgy.routes.get("/api/accounts/{id}", ctx -> ctx.json(DatabaseHandler.getAccountById(ctx.pathParam("id"))));

            figgy.routes.get("/api/accounts/{id}/posts", ctx -> {
                String twitterId = ctx.pathParam("id");
                int limit = ctx.queryParamAsClass("limit", Integer.class).getOrDefault(20);
                int offset = ctx.queryParamAsClass("offset", Integer.class).getOrDefault(0);
                List<String> contentFilters = ctx.queryParams("content");
                List<String> safetyFilters = ctx.queryParams("safety");
                String sort = ctx.queryParam("sort");
                ctx.json(DatabaseHandler.getPostsByUserIdPaged(twitterId, limit, offset, contentFilters, safetyFilters, sort));
            });

            figgy.routes.get("/api/artists", ctx -> {
                String q = ctx.queryParam("q");
                if (q != null && !q.isEmpty()) ctx.json(DatabaseHandler.searchArtists(q));
                else ctx.json(DatabaseHandler.getAllArtists());
            });

            figgy.routes.get("/api/artists/{id}", ctx -> ctx.json(DatabaseHandler.getArtistDetailsById(Integer.parseInt(ctx.pathParam("id")))));

            figgy.routes.get("/api/artists/slug/{name}", ctx -> {
                ArtistDetails details = DatabaseHandler.getArtistDetailsByName(ctx.pathParam("name"));
                if (details == null) ctx.status(404);
                else ctx.json(details);
            });

            figgy.routes.post("/api/search/image", ctx -> {
                UploadedFile file = ctx.uploadedFile("image");
                int threshold = ctx.queryParamAsClass("threshold", Integer.class).getOrDefault(10);

                if (threshold > 15) threshold = 15;
                if (threshold < 0) threshold = 0;

                if (file == null) {
                    ctx.status(400).json(Map.of("error", "No image uploaded"));
                    return;
                }

                try {
                    BufferedImage uploadedImage = ImageIO.read(file.content());
                    if (uploadedImage == null) {
                        ctx.status(400).json(Map.of("error", "Invalid image file"));
                        return;
                    }

                    ImageSimilarityService service = new ImageSimilarityService();
                    long uploadPHash = service.computeHash(uploadedImage, HashType.PHASH);

                    List<TwitterMedia> allMedia = DatabaseHandler.getAllMediaWithHashes();
                    List<Map<String, Object>> results = new ArrayList<>();

                    for (TwitterMedia m : allMedia) {
                        if (m.perceptualHash == null || m.perceptualHash.isEmpty()) continue;

                        try {
                            long dbPHash = Long.parseLong(m.perceptualHash);
                            int distance = DatabaseHandler.getHammingDistance(uploadPHash, dbPHash);

                            if (distance <= threshold) {
                                Map<String, Object> match = new HashMap<>();
                                match.put("media", m);
                                match.put("distance", distance);
                                results.add(match);
                            }
                        } catch (NumberFormatException e) {
                            // Skip malformed hashes
                        }
                    }

                    results.sort(Comparator.comparingInt(a -> (int) a.get("distance")));
                    ctx.json(results);

                } catch (Exception e) {
                    e.printStackTrace();
                    ctx.status(500).json(Map.of("error", "Internal processing error"));
                }
            });

            figgy.routes.get("/api/media/{id}", ctx -> ctx.json(DatabaseHandler.getMediaById(Integer.parseInt(ctx.pathParam("id")))));

            figgy.routes.get("/api/media/{id}/thumbnail", ctx -> {
                int mediaId = Integer.parseInt(ctx.pathParam("id"));
                TwitterMedia media = DatabaseHandler.getMediaById(mediaId);

                if (media == null) {
                    ctx.status(404).result("Media not found");
                    return;
                }

                String filename = media.localPath;
                String cacheKey = mediaId + "-thumb";

                if (thumbnailCache.containsKey(cacheKey)) {
                    ctx.contentType("image/jpeg").result(thumbnailCache.get(cacheKey));
                    return;
                }

                Path targetPath = Paths.get(filename).normalize();

                if (!targetPath.startsWith(Paths.get(config.imageDownloadPath).normalize()) || !Files.exists(targetPath)) {
                    ctx.status(404).result("File not found");
                    return;
                }

                if (filename.toLowerCase().endsWith(".mp4") || filename.toLowerCase().endsWith(".webm")) {
                    ctx.redirect("/images/" + filename);
                    return;
                }

                try {
                    long fileSize = Files.size(targetPath);
                    if (fileSize > 100 * 1024 * 1024) { // 100 MB limit
                        ctx.status(413).result("Image too large to generate thumbnail");
                        return;
                    }
                    BufferedImage original = ImageIO.read(targetPath.toFile());
                    if (original == null) {
                        ctx.status(415).result("Unsupported media type");
                        return;
                    }

                    int shrink = 2;
                    int origW = original.getWidth();
                    int origH = original.getHeight();
                    byte[] responseData;

                    if (origW > 400) {
                        //int targetHeight = (origH * targetWidth) / origW;
                        BufferedImage thumb = new BufferedImage(origW / shrink, origH / shrink, BufferedImage.TYPE_INT_RGB);
                        Graphics2D g2d = thumb.createGraphics();
                        g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                        g2d.drawImage(original, 0, 0, origW / shrink, origH / shrink, null);
                        g2d.dispose();

                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        ImageIO.write(thumb, "jpg", baos);
                        responseData = baos.toByteArray();
                    } else {
                        responseData = Files.readAllBytes(targetPath);
                    }

                    thumbnailCache.put(cacheKey, responseData);
                    ctx.contentType("image/jpeg").result(responseData);

                } catch (Exception e) {
                    e.printStackTrace();
                    ctx.status(500).result("Error generating thumbnail");
                }
            });

            // ==========================================
            // 3. AUTHENTICATED ROUTES
            // ==========================================
            figgy.routes.post("/api/auth/register", ctx -> {
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);
                String username = req.get("username");
                String email = req.get("email");
                String password = req.get("password");
                String inviteKey = req.get("inviteKey");

                if (username == null || password == null || password.length() < 6) {
                    ctx.status(400).json(Map.of("success", false, "error", "Invalid username or password (min 6 chars)"));
                    return;
                }

                String result = DatabaseHandler.registerUser(username, email, password, inviteKey);
                if (result.equals("Success")) {
                    ctx.json(Map.of("success", true, "message", "Registration successful. You can now log in."));
                } else {
                    ctx.status(400).json(Map.of("success", false, "error", result));
                }
            });

            figgy.routes.post("/api/login", ctx -> {
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);
                String identifier = req.get("identifier");
                String password = req.get("password");

                ArchiveUser user = DatabaseHandler.getUserByIdentifier(identifier);

                if (user != null && !user.banned && BCrypt.checkpw(password, user.passwordHash)) {

                    // Expiration: 3 Months (Approx 90 Days)
                    long secondsInThreeMonths = 90L * 24 * 60 * 60;
                    long expiresAt = Instant.now().getEpochSecond() + secondsInThreeMonths;

                    // Fetch existing token if already available, or construct a new persistent one
                    String token = DatabaseHandler.getOrCreateUserToken(user.id, expiresAt);

                    ctx.header("Set-Cookie", "SESSION_ID=" + token + "; HttpOnly; Path=/; SameSite=Strict; Max-Age=" + secondsInThreeMonths);
                    ctx.json(Map.of("success", true, "role", user.role, "username", user.username));
                } else {
                    ctx.status(401).json(Map.of("success", false, "error", "Invalid credentials or banned account."));
                }
            });

            figgy.routes.post("/api/logout", ctx -> {
                //disabled because there is only one token per account and deleting it is pointless - or worse - will break all other sessions
                /*
                String sessionId = ctx.cookie("SESSION_ID");
                if (sessionId != null) {
                    DatabaseHandler.deleteSession(sessionId);
                }
                 */

                ctx.header("Set-Cookie", "SESSION_ID=; HttpOnly; Path=/; Max-Age=0; SameSite=Strict");
                ctx.json(Map.of("success", true));
            });

            figgy.routes.get("/api/auth/me", ctx -> {
                String sessionId = ctx.cookie("SESSION_ID");
                if (sessionId != null) {
                    ArchiveUser session = DatabaseHandler.getSessionByToken(sessionId);
                    if (session != null) {
                        ctx.json(Map.of("success", true, "username", session.username, "role", session.role));
                        return;
                    }
                }
                ctx.status(401).json(Map.of("success", false));
            });

            figgy.routes.patch("/api/media/{id}", ctx -> {
                int mediaId = Integer.parseInt(ctx.pathParam("id"));
                @SuppressWarnings("unchecked")
                Map<String, Object> req = ctx.bodyAsClass(Map.class);

                if (req.containsKey("caption")) {
                    DatabaseHandler.setMediaCaption(String.valueOf(mediaId), (String) req.get("caption"));
                }
                if (req.containsKey("contentRating") || req.containsKey("safetyRating")) {
                    String content = (String) req.get("contentRating");
                    String safety = (String) req.get("safetyRating");
                    queueMediaRating(mediaId, content, safety);
                }

                ctx.json(Map.of("success", true, "message", "Media updated"));
            });

            figgy.routes.patch("/api/posts/{id}", ctx -> {
                String postId = ctx.pathParam("id");
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);

                String content = req.get("contentRating");
                String safety = req.get("safetyRating");
                if (content != null || safety != null) {
                    queuePostRating(postId, content, safety);
                }

                ctx.json(Map.of("success", true, "message", "Post updated"));
            });

            figgy.routes.get("/api/me", ctx -> {
                ArchiveUser session = ctx.attribute("userSession");
                if (session == null) {
                    ctx.status(401);
                    return;
                }
                ctx.json(DatabaseHandler.getUserProfile(session.id));
            });

            figgy.routes.patch("/api/me", ctx -> {
                ArchiveUser session = ctx.attribute("userSession");
                if (session == null) {
                    ctx.status(401);
                    return;
                }
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);

                String res = DatabaseHandler.updateUserProfile(
                        session.id, req.get("username"), req.get("email"), req.get("password"), req.get("aboutMe")
                );

                if (res.equals("Success")) {
                    // Force re-login if password or user data was updated to keep details accurate
                    String sessionId = ctx.cookie("SESSION_ID");
                    if (req.get("password") != null && sessionId != null) {
                        DatabaseHandler.deleteSession(sessionId);
                    }
                    ctx.header("Set-Cookie", "SESSION_ID=; HttpOnly; Path=/; Max-Age=0; SameSite=Strict");
                    ctx.json(Map.of("success", true, "username", req.get("username"), "requiresReauth", true));
                } else {
                    ctx.status(400).json(Map.of("success", false, "error", res));
                }
            });

            figgy.routes.delete("/api/me", ctx -> {
                ArchiveUser session = ctx.attribute("userSession");
                if (session == null) {
                    ctx.status(401);
                    return;
                }
                DatabaseHandler.deleteUser(session.id);
                DatabaseHandler.deleteSessionsByUserId(session.id);

                ctx.header("Set-Cookie", "SESSION_ID=; HttpOnly; Path=/; Max-Age=0; SameSite=Strict");
                ctx.json(Map.of("success", true));
            });

            // ==========================================
            // 4. ADMIN TASK ROUTES
            // ==========================================
            figgy.routes.post("/api/accounts", ctx -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> req = ctx.bodyAsClass(Map.class);
                String handle = (String) req.get("handle");
                String artistName = (String) req.get("artist");
                boolean downloadStatus = (Boolean) req.get("download");
                String accountSafetyRating = (String) req.get("safety");

                CompletableFuture.runAsync(() -> {
                    try {
                        TwitterAccount account = TwitterScraper.getUserProfileByName(handle);
                        if (account != null) {
                            DatabaseHandler.registerAccount(account.twitterId, account.screenName, account.displayName, artistName, downloadStatus, accountSafetyRating);
                        }
                    } catch (Exception e) { e.printStackTrace(); }
                });
                ctx.json(Map.of("success", true, "message", "Task queued: Add Account @" + handle));
            });

            figgy.routes.patch("/api/accounts/{handle}", ctx -> {
                String screenName = ctx.pathParam("handle");
                @SuppressWarnings("unchecked")
                Map<String, Object> req = ctx.bodyAsClass(Map.class);

                if (req.containsKey("displayName")) DatabaseHandler.setDisplayName(screenName, (String) req.get("displayName"));
                if (req.containsKey("accountStatus")) DatabaseHandler.setAccountStatus(screenName, (String) req.get("accountStatus"));
                if (req.containsKey("isProtected")) DatabaseHandler.setProtected(screenName, (Boolean) req.get("isProtected"));
                if (req.containsKey("downloadStatus")) DatabaseHandler.setDownloadStatus(screenName, (Boolean) req.get("downloadStatus"));
                if (req.containsKey("safetyRating")) DatabaseHandler.setAccountSafetyRating(screenName, (String) req.get("safetyRating"));

                ctx.json(Map.of("success", true, "message", "Edits submitted for " + screenName));
            });

            figgy.routes.delete("/api/accounts/{handle}", ctx -> {
                DatabaseHandler.deleteAccountByScreenName(ctx.pathParam("handle"));
                ctx.json(Map.of("success", true, "message", "Account deleted."));
            });

            figgy.routes.patch("/api/artists/{name}", ctx -> {
                String artistName = ctx.pathParam("name");
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);

                if (req.containsKey("description")) {
                    DatabaseHandler.setArtistDescriptionByName(artistName, req.get("description"));
                }
                ctx.json(Map.of("success", true, "message", "Artist updated."));
            });

            figgy.routes.post("/api/artists/{name}/aliases", ctx -> {
                String artistName = ctx.pathParam("name");
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);
                String res = DatabaseHandler.addAlias(artistName, req.get("aliasName"), req.get("safetyRating"));
                ctx.json(Map.of("success", true, "message", res));
            });

            figgy.routes.post("/api/tasks/scrape", ctx -> {
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);
                String postId = req.get("postId");
                CompletableFuture.runAsync(() -> {
                    try {
                        TwitterPost post = TwitterScraper.scrapePostById(postId);
                        TwitterAccount dbAccount = DatabaseHandler.getAccountById(post.twitterId);
                        if (dbAccount == null || dbAccount.twitterId == null) {
                            TwitterAccount profile = TwitterScraper.getUserProfileByName(post.screenName);
                            DatabaseHandler.registerAccount(profile.twitterId, profile.screenName, profile.displayName, profile.screenName, false, "Safe");
                            dbAccount = DatabaseHandler.getAccountById(post.twitterId);
                        }
                        TwitterScraper.scrapeFromPostId(dbAccount, postId,null);
                    } catch (Exception e) { e.printStackTrace(); }
                });
                ctx.json(Map.of("success", true, "message", "Scrape queued from post " + postId));
            });

            figgy.routes.post("/api/tasks/download", ctx -> {
                @SuppressWarnings("unchecked")
                Map<String, String> req = ctx.bodyAsClass(Map.class);
                String url = req.get("url");
                String contentRating = req.get("contentRating");
                String safetyRating = req.get("safetyRating");

                if (url == null || !url.contains("status/")) {
                    ctx.status(400).json(Map.of("success", false, "error", "Invalid URL"));
                    return;
                }

                CompletableFuture.runAsync(() -> {
                    try {
                        String postId = ExtractPostId.extract(url);
                        TwitterPost post = TwitterScraper.scrapePostById(postId);
                        TwitterAccount dbAccount = DatabaseHandler.getAccountById(post.twitterId);
                        if (dbAccount == null || dbAccount.twitterId == null) {
                            TwitterAccount profile = TwitterScraper.getUserProfileByName(post.screenName);
                            DatabaseHandler.registerAccount(profile.twitterId, profile.screenName, profile.displayName, profile.screenName, false, "Safe");
                        }
                        DatabaseHandler.setPostRatings(post.postId, contentRating, safetyRating);
                    } catch (Exception e) { e.printStackTrace(); }
                });
                ctx.json(Map.of("success", true, "message", "Download post queued."));
            });

            figgy.routes.get("/api/keys", ctx -> {
                int page = ctx.queryParamAsClass("page", Integer.class).getOrDefault(1);
                int limit = 10;
                int offset = (page - 1) * limit;
                ctx.json(DatabaseHandler.getKeysPaged(limit, offset));
            });

            figgy.routes.post("/api/keys", ctx -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> req = ctx.bodyAsClass(Map.class);
                String role = (String) req.get("role");
                int maxUses = Integer.parseInt(req.getOrDefault("maxUses", "-1").toString());
                long expiresAt = Long.parseLong(req.getOrDefault("expiresAt", "-1").toString());

                ArchiveUser session = ctx.attribute("userSession");
                if (session == null) {
                    ctx.status(401);
                    return;
                }

                InviteKey newKey = DatabaseHandler.generateKey(role, maxUses, expiresAt, session.id);
                ctx.json(Map.of("success", true, "key", newKey.inviteKey));
            });

            figgy.routes.patch("/api/keys/{id}", ctx -> {
                int id = Integer.parseInt(ctx.pathParam("id"));
                @SuppressWarnings("unchecked")
                Map<String, Object> req = ctx.bodyAsClass(Map.class);
                String role = (String) req.get("role");
                int maxUses = Integer.parseInt(req.get("maxUses").toString());
                long expiresAt = Long.parseLong(req.getOrDefault("expiresAt", "-1").toString());

                DatabaseHandler.updateKey(id, role, maxUses, expiresAt);
                ctx.json(Map.of("success", true));
            });

            figgy.routes.delete("/api/keys/{id}", ctx -> {
                int id = Integer.parseInt(ctx.pathParam("id"));
                DatabaseHandler.deleteKey(id);
                ctx.json(Map.of("success", true));
            });

            figgy.routes.get("/api/users", ctx -> {
                int page = ctx.queryParamAsClass("page", Integer.class).getOrDefault(1);
                int limit = 10;
                int offset = (page - 1) * limit;
                ctx.json(DatabaseHandler.getUsersPaged(limit, offset));
            });

            figgy.routes.patch("/api/users/{id}", ctx -> {
                int id = Integer.parseInt(ctx.pathParam("id"));
                @SuppressWarnings("unchecked")
                Map<String, Object> req = ctx.bodyAsClass(Map.class);

                String role = (String) req.get("role");
                boolean banned = (Boolean) req.get("banned");
                String note = (String) req.get("note");

                DatabaseHandler.updateUserAdmin(id, role, banned, note);

                // Delete active sessions for this updated user
                DatabaseHandler.deleteSessionsByUserId(id);
                ctx.json(Map.of("success", true));
            });

            // Admin: Get the active bot token for a specific user ID
            figgy.routes.get("/api/users/{id}/token", ctx -> {
                int targetUserId = Integer.parseInt(ctx.pathParam("id"));
                String token = DatabaseHandler.getBotTokenByUserId(targetUserId);

                if (token != null) {
                    ctx.json(Map.of("success", true, "token", token));
                } else {
                    ctx.json(Map.of("success", false, "error", "No active bot token exists for this user."));
                }
            });

            // Admin: Generate a new bot token for a specific user ID
            figgy.routes.post("/api/users/{id}/token", ctx -> {
                int targetUserId = Integer.parseInt(ctx.pathParam("id"));
                String newToken = DatabaseHandler.generateBotToken(targetUserId);

                ctx.json(Map.of("success", true, "token", newToken, "message", "Token generated successfully."));
            });

            // Admin: Revoke an existing bot token for a specific user ID
            figgy.routes.delete("/api/users/{id}/token", ctx -> {
                int targetUserId = Integer.parseInt(ctx.pathParam("id"));
                DatabaseHandler.revokeBotToken(targetUserId);

                ctx.json(Map.of("success", true, "message", "Bot token revoked."));
            });

            // ==========================================
            // 5. SPA ROUTING & FALLBACKS
            // ==========================================
            Handler spaHandler = ctx -> {
                Path path = Paths.get("public/index.html");
                if (Files.exists(path)) ctx.html(Files.readString(path));
                else ctx.status(404).result("index.html not found in public/ folder");
            };

            figgy.routes.get("/artists", spaHandler);
            figgy.routes.get("/admin", spaHandler);
            figgy.routes.get("/admin/keys", spaHandler);
            figgy.routes.get("/admin/users", spaHandler);
            figgy.routes.get("/me", spaHandler);

            figgy.routes.get("/account/{id}", ctx -> {
                String accountId = ctx.pathParam("id");
                TwitterAccount account = DatabaseHandler.getAccountById(accountId);
                assert account != null;
                WebEmbed.serveAccountEmbedPage(ctx,account);
            });

            figgy.routes.get("/artist/{name}", ctx -> {
                String artistName = ctx.pathParam("name");
                ArtistDetails artistDetails = DatabaseHandler.getArtistDetailsByName(artistName);
                assert artistDetails != null;
                WebEmbed.serveArtistEmbedPage(ctx,artistDetails);
            });

            // Discord OpenGraph intercept handlers for precise embeds:
            figgy.routes.get("/post/{id}", ctx -> {
                String postId = ctx.pathParam("id");
                TwitterPost post = DatabaseHandler.getPostDetails(postId);
                WebEmbed.serveEmbedPage(ctx, post, null);
            });

            figgy.routes.get("/media/{id}", ctx -> {
                int mediaId;
                try {
                    mediaId = Integer.parseInt(ctx.pathParam("id"));
                } catch (NumberFormatException e) {
                    ctx.status(400).result("Invalid media ID");
                    return;
                }
                TwitterMedia m = DatabaseHandler.getMediaById(mediaId);
                WebEmbed.serveEmbedPage(ctx, null, m);
            });

            figgy.routes.get("/oembed", WebEmbed::serveoEmbed);

            figgy.routes.error(404, ctx -> {
                if (ctx.path().startsWith("/images")) serveDirectoryListing(ctx);
                else if (!ctx.path().startsWith("/api")) ctx.html(Files.readString(Paths.get("public/index.html")));
            });

            //figgy.routes.get("/activity/{id}", WebServer::serveActivityPub);
            figgy.routes.get("/api/v1/statuses/{id}", WebEmbed::serveActivityPub);
            figgy.routes.get("/users/{handle}/statuses/{id}", WebEmbed::serveActivityPub);
        }).start(config.port);

        System.out.println("Web Interface started at http://localhost:" + config.port);
    }

    private static void serveDirectoryListing(Context ctx) throws IOException {
        String reqPath = ctx.path().replaceFirst("^/images/?", "");
        Path targetPath = Paths.get(config.imageDownloadPath, reqPath).normalize();

        if (!targetPath.startsWith(Paths.get(config.imageDownloadPath).normalize())) {
            ctx.status(403).result("Forbidden");
            return;
        }

        if (!Files.isDirectory(targetPath)) {
            ctx.status(404).result("File not found");
            return;
        }

        if (!ctx.path().endsWith("/")) {
            ctx.redirect(ctx.path() + "/");
            return;
        }

        ctx.status(200);
        StringBuilder listItems = new StringBuilder();
        if (!reqPath.isEmpty()) listItems.append("<li><a href=\"../\">../ (Parent Directory)</a></li>\n");

        try (Stream<Path> paths = Files.list(targetPath)) {
            paths.sorted((p1, p2) -> {
                boolean d1 = Files.isDirectory(p1);
                boolean d2 = Files.isDirectory(p2);
                if (d1 && !d2) return -1;
                if (!d1 && d2) return 1;
                return p1.getFileName().compareTo(p2.getFileName());
            }).forEach(p -> {
                String name = p.getFileName().toString();
                String href = Files.isDirectory(p) ? name + "/" : name;
                listItems.append("<li><a href=\"").append(href).append("\">").append(href).append("</a></li>\n");
            });
        } catch (Exception e) {
            ctx.status(500).result("Error reading directory contents.");
            return;
        }

        Path templatePath = Paths.get("public/directory.html");
        if (Files.exists(templatePath)) {
            String html = Files.readString(templatePath).replace("{{PATH}}", "/images/" + reqPath).replace("{{FILES}}", listItems.toString());
            ctx.html(html);
        } else {
            ctx.html("<ul>" + listItems + "</ul>");
        }
    }
}
