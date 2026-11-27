package katworks.web;

import io.javalin.http.Context;
import katworks.database.DatabaseHandler;
import katworks.impl.*;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

public class WebEmbed {
    //html sanitization helper
    private static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
    //image location helper
    private static String getMediaUrl(String host, TwitterMedia m) {
        try {
            String encodedContent = URLEncoder.encode(m.contentRating, StandardCharsets.UTF_8).replace("+", "%20");
            String encodedSafety = URLEncoder.encode(m.safetyRating, StandardCharsets.UTF_8).replace("+", "%20");
            String encodedFile = URLEncoder.encode(Paths.get(m.localPath).getFileName().toString(), StandardCharsets.UTF_8).replace("+", "%20");
            return host + "/images/" + encodedContent + "/" + encodedSafety + "/" + encodedFile;
        } catch (Exception e) {
            return host + "/api/media/" + m.id + "/thumbnail"; // safe fallback
        }
    }
    //mastodon spoof
    public static void serveActivityPub(Context ctx) {
        String targetId = ctx.pathParam("id");
        String hostUrl = ctx.scheme() + "://" + ctx.host();
        String desc = "";
        String contentRating = "";
        String safetyRating = "";
        String sourceUrl = "";
        long postDate;
        List<TwitterMedia> postMedia;
        TwitterAccount account;

        //try to resolve the ID we are looking up for discord as a post first
        TwitterPost post = DatabaseHandler.getPostDetails(targetId);

        //if that fails, look it up as a media id
        if (post != null) {
            sourceUrl = hostUrl + "/post/" + targetId;
            desc = post.postText != null ? escapeHtml(post.postText) : "";
            contentRating = post.contentRating;
            safetyRating = post.safetyRating;
            account = DatabaseHandler.getAccountById(post.twitterId);
            postDate = post.postDate;
            postMedia = post.media;
        } else {
            TwitterMedia media = DatabaseHandler.getMediaById(Integer.parseInt(targetId));
            sourceUrl = hostUrl + "/media/" + targetId;
            desc = media.caption != null ? escapeHtml(media.caption) : "";
            contentRating = media.contentRating;
            safetyRating = media.safetyRating;
            TwitterPost postTemp = DatabaseHandler.getPostDetails(media.postId);
            postDate = postTemp.postDate;
            account = DatabaseHandler.getAccountById(postTemp.twitterId);
            postMedia = Collections.singletonList(media);
        }
        //TODO: 404 on media and post resolve fail.

        if (!desc.isEmpty()) desc += "<br><br>";
        desc += "<b>Rating: " + contentRating + " / " + safetyRating + "</b>";
        desc = desc.replace("\n", "<br>");

        Map<String, Object> activity = new LinkedHashMap<>();
        Map<String, Object> application = new LinkedHashMap<>();
        Map<String, Object> accountMastodon = new LinkedHashMap<>();

        /*activity.put("@context", List.of(
                "https://www.w3.org/ns/activitystreams",
                Map.of("sensitive", "as:sensitive")
        ));
        */
        //activity.put("type", "Note");
        activity.put("id",targetId);
        activity.put("url",sourceUrl);
        activity.put("uri",sourceUrl);
        //if (post.postDate > 0) {
        activity.put("created_at", Instant.ofEpochSecond(postDate).toString());
        //}
        activity.put("edited_at",null);
        activity.put("reblog",null);
        activity.put("in_reply_to_id",null);
        activity.put("in_reply_to_account_id",null);
        activity.put("language","en");
        activity.put("content", desc);
        activity.put("spoiler_text",""); //account.displayName + " (@" + account.screenName + ")"
        activity.put("visibility","public");

        application.put("name","Sandstar Archive");
        application.put("website",null);
        activity.put("application",application);
        //activity.put("attributedTo", hostUrl + "/activity/users/" + screenName);

        // FxTwitter includes these explicitly
        //activity.put("summary", null);
        //activity.put("sensitive", "NSFW".equalsIgnoreCase(post.safetyRating)); // True if NSFW
        accountMastodon.put("id","456");
        accountMastodon.put("display_name","");
        accountMastodon.put("username",account.screenName);
        accountMastodon.put("acct",account.screenName);
        accountMastodon.put("url",sourceUrl);
        accountMastodon.put("uri",sourceUrl);
        accountMastodon.put("created_at","0");
        accountMastodon.put("locked",false);
        accountMastodon.put("bot",false);
        accountMastodon.put("discoverable",true);
        accountMastodon.put("indexable",false);
        accountMastodon.put("group",false);
        //accountMastodon.put("avatar","https://cdn.discordapp.com/attachments/1100888255483875428/1159591754538942514/genbaneko_transparent.png");
        //accountMastodon.put("avatar_static","https://cdn.discordapp.com/attachments/1100888255483875428/1159591754538942514/genbaneko_transparent.png");
        //accountMastodon.put("header","https://cdn.discordapp.com/attachments/1100888255483875428/1159591754538942514/genbaneko_transparent.png");
        //accountMastodon.put("header_static","https://cdn.discordapp.com/attachments/1100888255483875428/1159591754538942514/genbaneko_transparent.png");
        accountMastodon.put("followers_number",0);
        accountMastodon.put("following_count",0);
        accountMastodon.put("statuses_count",0);
        accountMastodon.put("hide_collections",false);
        accountMastodon.put("noindex",false);
        accountMastodon.put("emojis",List.of());
        accountMastodon.put("roles",List.of());
        accountMastodon.put("fields",List.of());
        activity.put("account",accountMastodon);
        activity.put("media_attachments",List.of());
        activity.put("mentions",List.of());
        activity.put("tags",List.of());
        activity.put("emojis",List.of());
        activity.put("card",null);
        activity.put("poll",null);

        List<Map<String, Object>> attachments = new ArrayList<>();
        if (postMedia != null) {
            for (TwitterMedia m : postMedia) {
                if (m.localPath == null) continue;
                String mediaUrl = getMediaUrl(hostUrl, m);

                if (m.mediaType.equalsIgnoreCase("png") || m.mediaType.equalsIgnoreCase("jpg")) {
                    Map<String, Object> att = new LinkedHashMap<>();
                    Map<String, Object> meta = new LinkedHashMap<>();
                    Map<String, Object> original = new LinkedHashMap<>();
                    att.put("id", String.valueOf(m.mediaIndex));
                    att.put("type", "image");
                    att.put("url", mediaUrl);
                    att.put("preview_url", null);
                    att.put("preview_remote_url", null);
                    att.put("text_url", null);
                    att.put("description", m.caption);
                    original.put("width", 1200);
                    original.put("height", 800);
                    original.put("size", "1200x800");
                    original.put("aspect", 1.5);
                    meta.put("original", original);
                    att.put("meta", meta);
                    attachments.add(att);
                } else {
                    Map<String, Object> att = new LinkedHashMap<>();
                    Map<String, Object> meta = new LinkedHashMap<>();
                    Map<String, Object> original = new LinkedHashMap<>();
                    att.put("id", String.valueOf(m.mediaIndex));
                    att.put("type", "video");
                    att.put("url", mediaUrl);
                    //att.put("remote_url",mediaUrl);
                    att.put("preview_url","https://cdn.discordapp.com/attachments/1100888255483875428/1159591754538942514/genbaneko_transparent.png");
                    att.put("preview_remote_url",null);
                    att.put("text_url",null);
                    att.put("description", m.caption);
                    original.put("width", 1280);
                    original.put("height", 720);
                    original.put("size", "1280x720");
                    original.put("aspect", 1.778);
                    meta.put("original", original);
                    att.put("meta", meta);
                    attachments.add(att);
                }
            }
        }

        if (!attachments.isEmpty()) {
            activity.put("media_attachments", attachments);
        }

        ctx.contentType("application/activity+json; charset=utf-8");
        ctx.json(activity);
    }

    // Shared method to handle OpenGraph and oEmbed injection for Discord
    public static void serveEmbedPage(Context ctx, TwitterPost post, TwitterMedia singleMedia) throws IOException {
        Path path = Paths.get("public/index.html");
        if (!Files.exists(path)) {
            ctx.status(404).result("index.html not found");
            return;
        }

        String html = Files.readString(path);
        //fallback
        if (post == null && singleMedia == null) {
            //todo: return an opengraph/oembed/mastodon spoof that says default info or not found
            //opengraph tags for when post and media are not found
            StringBuilder og = new StringBuilder();
            og.append("<meta property=\"og:site_name\" content=\"Sandstar Archive\" />\n");
            og.append("<meta name=\"og:title\" content=\"Requested post/media content not found.\" />\n");
            String notFound = "The linked post or media ID in the URL was not found. It may not be saved in this archive, however it may still exist on x.com.";
            og.append("<meta property=\"og:description\" content=\"").append(notFound).append("\" />\n");
            og.append("<meta name=\"theme-color\" content=\"#AA3311\" />\n");
            html = html.replace("</head>", og.toString() + "</head>");
            ctx.html(html);
            return;
        }
        //if this is a media only embed, retrieve the whole post for the rest of the details
        String targetId = ""; //targetId is the mediaId or postId depending on what was requested
        if (post == null) {
            targetId = String.valueOf(singleMedia.id);
            post = DatabaseHandler.getPostDetails(singleMedia.postId);
        } else {
            targetId = post.postId;
        }

        TwitterAccount account = post != null ? DatabaseHandler.getAccountById(post.twitterId) : null;
        String hostUrl = ctx.scheme() + "://" + ctx.host();
        String title = account.displayName + " (@" + account.screenName + ")";
        StringBuilder og = new StringBuilder();

        og.append("<meta property=\"og:site_name\" content=\"Sandstar Archive\" />\n"); //note: controls footer text in mastodon spoof embed
        og.append("<meta name=\"og:title\" content=\"" + title + "\" />\n"); //note: og:title must be formatted "displayName (@screenName)" strictly to override mastodon spoof's author field
        og.append("<meta name=\"theme-color\" content=\"#1DA1F2\" />\n");

        String desc = "";
        if (singleMedia != null) {
            desc = (singleMedia.caption != null && !singleMedia.caption.isEmpty() ? singleMedia.caption : "");
            if (!desc.isEmpty()) desc += "\n\n";
            desc += "Rating: " + singleMedia.contentRating + " / " + singleMedia.safetyRating;
        } else {
            desc = (post.postText != null ? post.postText : "");
            if (!desc.isEmpty()) desc += "\n\n";
            desc += "Rating: " + post.contentRating + " / " + post.safetyRating;
        }

        og.append("<meta property=\"og:description\" content=\"").append(escapeHtml(desc)).append("\" />\n");

        /*
        if (post != null && post.postDate > 0) {
            String isoDate = Instant.ofEpochSecond(post.postDate).toString();
            og.append("<meta property=\"article:published_time\" content=\"").append(isoDate).append("\" />\n");
        }

        //og.append("<meta property=\"og:type\" content=\"article\" />\n");

        List<TwitterMedia> mediaList = singleMedia != null ? List.of(singleMedia) :
                (post != null && post.media != null ? post.media : Collections.emptyList());

        if (!mediaList.isEmpty()) {
            boolean hasVideo = mediaList.stream().anyMatch(m -> m.mediaType != null && m.mediaType.contains("mp4"));

            for (TwitterMedia m : mediaList) {
                if (m.localPath == null) continue;
                String mediaUrl = getMediaUrl(hostUrl, m);

                if (m.mediaType != null && m.mediaType.contains("mp4")) {
                    og.append("<meta property=\"og:video\" content=\"").append(mediaUrl).append("\" />\n");
                    og.append("<meta property=\"og:video:secure_url\" content=\"").append(mediaUrl).append("\" />\n");
                    og.append("<meta property=\"og:video:type\" content=\"video/mp4\" />\n");

                    if (m.width > 0 && m.height > 0) {
                        og.append("<meta property=\"og:video:width\" content=\"").append(m.width).append("\" />\n");
                        og.append("<meta property=\"og:video:height\" content=\"").append(m.height).append("\" />\n");
                    }
                } else {
                    og.append("<meta property=\"og:image\" content=\"").append(mediaUrl).append("\" />\n");

                    if (m.width > 0 && m.height > 0) {
                        og.append("<meta property=\"og:image:width\" content=\"").append(m.width).append("\" />\n");
                        og.append("<meta property=\"og:image:height\" content=\"").append(m.height).append("\" />\n");
                    }
                }
            }
        }
        */
        // oEmbed discovery link
        String pageUrl = hostUrl + ctx.path();
        String encodedPageUrl = URLEncoder.encode(pageUrl, StandardCharsets.UTF_8);
        String oembedLink = "<link rel=\"alternate\" type=\"application/json+oembed\" href=\"/oembed?url=" + encodedPageUrl + "\" title=\"Sandstar Archive\" />\n";
        og.append(oembedLink);

        //mastodon v1/activitypub spoof links
        String activityPubLink = "<link href=\"/users/ThisDoesntMatter/statuses/" + targetId + "\" rel=\"alternate\" type=\"application/activity+json\"/>\n" +
                "<link href=\"/api/v1/statuses/" + targetId + "\" rel=\"alternate\" type=\"application/activity+json\"/>\n";
        og.append(activityPubLink);

        html = html.replace("</head>", og.toString() + "</head>");
        ctx.html(html);
    }

    public static void serveAccountEmbedPage(Context ctx, TwitterAccount account) throws IOException {
        Path path = Paths.get("public/index.html");
        if (!Files.exists(path)) {
            ctx.status(404).result("index.html not found");
            return;
        }
        String html = Files.readString(path);

        StringBuilder og = new StringBuilder();
        og.append("<meta name=\"og:title\" content=\"@" + account.screenName + "\" />\n");
        og.append("<meta name=\"theme-color\" content=\"#1DA1F2\" />\n");
        og.append("<meta property=\"og:type\" content=\"rich\" />\n");

        String desc = "Screen Name: " + account.screenName + "\n" +
                "Display Name: " + account.displayName + "\n" +
                "Safety Rating: " + account.safetyRating + "\n" +
                "Status: " + account.accountStatus + "\n" +
                "Download Status: " + account.downloadStatus + "\n" +
                "Twitter ID: " + account.twitterId + "\n" +
                "Artist ID: " + account.artistId + "\n" +
                "Last Scraped Post ID: " + account.lastScrapedId + "\n";

        og.append("<meta property=\"og:description\" content=\"").append(escapeHtml(desc)).append("\" />\n");

        //shitfuck discord component embed
        og.append("<script id=\"discord:component-embed\" type=\"application/json\">\n");
        JSONObject object = new JSONObject().put("component",new JSONObject().put("type",17).put("accent_color",1942002).put("components", new JSONArray().put(new JSONObject().put("type",10).put("content","## [" + account.screenName + "](" + ctx.scheme() + "://" + ctx.host() + "/account/" + account.twitterId + ")\n" + desc))));
        og.append(object.toString(1));
        og.append("</script>");
        html = html.replace("</head>", og.toString() + "</head>");
        ctx.html(html);
    }

    public static void serveArtistEmbedPage(Context ctx, ArtistDetails artistDetails) throws IOException {
        Path path = Paths.get("public/index.html");
        if (!Files.exists(path)) {
            ctx.status(404).result("index.html not found");
            return;
        }
        String html = Files.readString(path);

        String aliasString = artistDetails.aliases.stream().map(a -> a.aliasName + " (" + a.safetyRating + ")").collect(Collectors.joining(", "));
        String accountsString = artistDetails.accounts.stream().map(ac -> "- [" + ac.displayName + " (@" + ac.screenName + ")](" + ctx.scheme() + "://" + ctx.host() + "/account/" + ac.twitterId + ")\n-# Status: " + ac.accountStatus + " · Safety Rating: " + ac.safetyRating).collect(Collectors.joining("\n"));

        StringBuilder og = new StringBuilder();
        //og.append("<meta property=\"og:site_name\" content=\"Sandstar Archive\" />\n"); //note: controls footer text in mastodon spoof embed
        og.append("<meta name=\"og:title\" content=\"" + artistDetails.name + "\" />\n");
        og.append("<meta name=\"theme-color\" content=\"#1DA1F2\" />\n");
        og.append("<meta property=\"og:type\" content=\"rich\" />\n");

        String desc = "Description: " + artistDetails.description + "\n" +
                "Aliases: " + aliasString + "\n" +
                "Artist ID: " + artistDetails.id + "\n\n" +
                artistDetails.name + " is connected to the accounts below.\n";

        og.append("<meta property=\"og:description\" content=\"").append(escapeHtml(desc + accountsString + "\n")).append("\" />\n");

        //shitfuck discord component embed
        og.append("<script id=\"discord:component-embed\" type=\"application/json\">\n");
        JSONObject object = new JSONObject().put("component",new JSONObject().put("type",17).put("accent_color",1942002).put("components", new JSONArray().put(new JSONObject().put("type",10).put("content","## [" + artistDetails.name + "](" + ctx.scheme() + "://" + ctx.host() + "/artist/" + artistDetails.name + ")\n" + desc)).put(new JSONObject().put("type",14).put("divider",true).put("spacing",1)).put(new JSONObject().put("type",10).put("content",accountsString + "\n"))));
        og.append(object.toString(1));
        og.append("</script>");
        html = html.replace("</head>", og.toString() + "</head>");
        ctx.html(html);
    }

    //oEmbed serving largely doesnt do anything, but i couldnt make myself remove this
    public static void serveoEmbed(Context ctx) {
        String urlParam = ctx.queryParam("url");
        if (urlParam == null || urlParam.isEmpty()) {
            ctx.status(400).result("url parameter is required");
            return;
        }

        String baseUrl = ctx.scheme() + "://" + ctx.host();
        String authorName = "Unknown Artist";
        String screenName = "unknown";
        String description = "No description available.";
        String authorUrl = urlParam; // fallback

        TwitterPost post = null;
        TwitterMedia media = null;
        TwitterAccount account = null;

        try {
            URI uri = new URI(urlParam);
            String path = uri.getPath();

            if (path.startsWith("/post/")) {
                String postId = path.substring("/post/".length());
                post = DatabaseHandler.getPostDetails(postId);
            } else if (path.startsWith("/media/")) {
                String mediaIdStr = path.substring("/media/".length());
                int mediaId = Integer.parseInt(mediaIdStr);
                media = DatabaseHandler.getMediaById(mediaId);
                if (media != null) {
                    post = DatabaseHandler.getPostDetails(media.postId);
                }
            }
            if (post != null) {
                account = DatabaseHandler.getAccountById(post.twitterId);
                authorUrl = baseUrl + "/post/" + post.postId; // always link to post URL

            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        if (account != null) {
            authorName = account.displayName != null ? account.displayName : authorName;
            screenName = account.screenName != null ? account.screenName : screenName;
        }

        if (media != null) {
            description = (media.caption != null && !media.caption.isEmpty() ? media.caption : "");
            if (!description.isEmpty()) description += "\n\n";
            description += "Rating: " + media.contentRating + " / " + media.safetyRating;
        } else if (post != null) {
            description = (post.postText != null ? post.postText : "");
            if (!description.isEmpty()) description += "\n\n";
            description += "Rating: " + post.contentRating + " / " + post.safetyRating;
        }

        String fullAuthorName = authorName + " (@" + screenName + ")";

        Map<String, Object> oembed = new LinkedHashMap<>();
        oembed.put("type", "rich");
        oembed.put("version", "1.0");
        oembed.put("title","Embed");
        oembed.put("author_name", fullAuthorName);
        oembed.put("author_url", authorUrl);
        oembed.put("provider_name", "Sandstar Archive");
        oembed.put("provider_url", baseUrl);
        //oembed.put("description", description);
        //oembed.put("width", 550);
        //oembed.put("height", 400);

        ctx.contentType("application/json");
        ctx.json(oembed);
    }
}
