package katworks.util;

import dev.seeight.twitterscraper.TwitterApi;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static katworks.Main.scrapeAccounts;

public class Config {
    public boolean scrapingEnabled;
    public ArrayList<String> contentRatings = new ArrayList<>(); ///array of possible content ratings for posts. (kf, nonkf, rejected)
    public ArrayList<String> safetyRatings = new ArrayList<>(); ///array of possible safety ratings for posts and accounts. (safe, nsfw, nsfl)
    public int checkIntervalHours; ///how often to run the download loop in hours.

    public String databasePath; ///path to the .db file of the database.
    public String imageDownloadPath; ///path to the root of where images will be downloaded.

    public boolean discordEnabled; ///if the Discord bot frontend should be enabled.
    public String botToken; ///the discord bot token.
    public String serverID; ///the ID of the server we are using as our frontend.
    public ArrayList<String> channelsForSafetyRatings = new ArrayList<>(); ///the corresponding channelIDs for each of the contentRatings.
    public String rejectedChannel; ///the channel ID for rejected images.
    public String statusChannel; ///the channel ID to send status updates and errors to.
    public String accountsChannel; ///the channel ID for account threads
    public String allowedUsersRoleID; ///the ID of the role that allows users to make changes.

    public boolean webEnabled; ///if the website/API should be enabled
    public int port; ///the port the web server should serve on

    /**
     * Creates a config with defaults for the user to edit and set as they want.
     */
    public static void create() {
        JSONObject configRoot = new JSONObject();

        JSONObject archiveConfig = new JSONObject();
        archiveConfig.put("ScrapingEnabled",true);
        archiveConfig.put("ContentRatings", new JSONArray().put("KF").put("NonKF").put("Rejected"));
        archiveConfig.put("SafetyRatings", new JSONArray().put("Safe").put("NSFW").put("NSFL"));
        archiveConfig.put("CheckIntervalHours",2);

        JSONObject databaseConfig = new JSONObject();
        databaseConfig.put("DatabasePath","archive.db");
        databaseConfig.put("ImageDownloadPath","ArchiveImages");

        JSONObject discordConfig = new JSONObject();
        discordConfig.put("Enabled",true);
        discordConfig.put("BotToken","Make a new bot for this.");
        discordConfig.put("ServerID","Make a new server for this.");
        discordConfig.put("RawChannelFeed","ID for your #raw-feed channel. This is where all posts go, for now.");
        discordConfig.put("ChannelsForSafetyRatings", new JSONArray().put("ID for your #Safe channel.").put("ID for your #NSFW channel.").put("ID for your #NSFL channel."));
        discordConfig.put("RejectedChannel","ID for your #rejected channel. By the way, the channels in ChannelsForSafetyRatings need to correspond to the number and position of the ratings you put in SafetyRatings.");
        discordConfig.put("AccountsChannel","ID for your accounts channel for threads to be made in.");
        discordConfig.put("AllowedUsersRoleID","Role ID for the role that allows users to mark posts.");

        JSONObject webConfig = new JSONObject();
        webConfig.put("Enabled",true);
        webConfig.put("Port",7070);

        JSONArray scrapersConfig = new JSONArray();
        JSONObject exampleConfig = new JSONObject();
        exampleConfig.put("AccountNumber", 0);
        exampleConfig.put("AccountName","put the name of the account here (this is just for organization). accountNumber is used for scraper priority, with 0 being the account used for manual scrapes.");
        exampleConfig.put("bearerAuthorization","Bearer [token goes here. it needs \"Bearer \" in front of it.]");
        exampleConfig.put("cookie","this usually has twid= and other things attached to it");
        exampleConfig.put("userAgent","just copy your browser's user agent");
        exampleConfig.put("csrfToken","you can find all of this by using inspect element, network, and refreshing to see what comes in");
        scrapersConfig.put(exampleConfig);

        configRoot.put("Archive",archiveConfig);
        configRoot.put("Database",databaseConfig);
        configRoot.put("Discord",discordConfig);
        configRoot.put("Web",webConfig);
        configRoot.put("Scrapers",scrapersConfig);

        WriteFile.write("config.json",configRoot.toString(1));
    }

    /**
     * Reads the existing config located at ./config.json and creates a new Config object from its data.
     * @return A Config object containing the data from the config.
     */
    public static Config read() {
        Config config = new Config();
        JSONObject configRoot = new JSONObject(ReadFile.readFull("config.json"));
        JSONObject archiveConfig = configRoot.getJSONObject("Archive");
        JSONObject databaseConfig = configRoot.getJSONObject("Database");
        JSONObject discordConfig = configRoot.getJSONObject("Discord");
        JSONObject webConfig = configRoot.getJSONObject("Web");
        JSONArray xAccounts = configRoot.getJSONArray("Scrapers");
        //archive-wide config
        for (int c = 0; c < archiveConfig.getJSONArray("ContentRatings").length(); c++) {
            config.contentRatings.add(archiveConfig.getJSONArray("ContentRatings").getString(c));
        }
        for (int s = 0; s < archiveConfig.getJSONArray("SafetyRatings").length(); s++) {
            config.safetyRatings.add(archiveConfig.getJSONArray("SafetyRatings").getString(s));
        }
        config.contentRatings.add("Waiting"); //Waiting is a special rating that is used in case no rating has been assigned yet. It is basically "null."
        config.safetyRatings.add("Waiting");
        config.checkIntervalHours = archiveConfig.getInt("CheckIntervalHours");
        config.scrapingEnabled = archiveConfig.getBoolean("ScrapingEnabled");
        //database config
        config.databasePath = databaseConfig.getString("DatabasePath");
        config.imageDownloadPath = databaseConfig.getString("ImageDownloadPath");
        //discord config
        config.discordEnabled = discordConfig.getBoolean("Enabled");
        config.botToken = discordConfig.getString("BotToken");
        config.serverID = discordConfig.getString("ServerID");
        for (int cs = 0; cs < discordConfig.getJSONArray("ChannelsForSafetyRatings").length(); cs++) {
            config.channelsForSafetyRatings.add(discordConfig.getJSONArray("ChannelsForSafetyRatings").getString(cs));
        }
        config.rejectedChannel = discordConfig.getString("RejectedChannel");
        config.statusChannel = discordConfig.getString("StatusChannel");
        config.accountsChannel = discordConfig.getString("AccountsChannel");
        config.allowedUsersRoleID = discordConfig.getString("AllowedUsersRoleID");
        //web config
        config.webEnabled = webConfig.getBoolean("Enabled");
        config.port = webConfig.getInt("Port");
        //x accounts
        for (int i = 0; i < xAccounts.length(); i++) {
            JSONObject accountEntry = xAccounts.getJSONObject(i);
            TwitterApi account = TwitterApi.newTwitterApi();
            account.bearerAuthorization = accountEntry.getString("bearerAuthorization");
            account.cookie = accountEntry.getString("cookie");
            account.userAgent = accountEntry.getString("userAgent");
            account.csrfToken = accountEntry.getString("csrfToken");
            //accounts are started in main.
            //add account with account number as the index
            scrapeAccounts.add(accountEntry.getInt("AccountNumber"), account);
        }

        return config;
    }

    /**
     * Ensure the image download directories exist by creating them.
     */
    public void ensureDirectories() {
        for (String contentRating : this.contentRatings) {
            if (!Files.exists(Path.of(this.imageDownloadPath + "/" + contentRating))) {
                try {
                    Files.createDirectories(Path.of(this.imageDownloadPath + "/" + contentRating));
                } catch (IOException e) {throw new RuntimeException(e);}
            }
            for (String safetyRating : this.safetyRatings) {
                if (!Files.exists(Path.of(this.imageDownloadPath + "/" + contentRating + "/" + safetyRating))) {
                    try {
                        Files.createDirectories(Path.of(this.imageDownloadPath + "/" + contentRating + "/" + safetyRating));
                    } catch (IOException e) {throw new RuntimeException(e);}
                }
            }
        }
    }
}
