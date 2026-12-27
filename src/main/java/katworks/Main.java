package katworks;

import dev.seeight.twitterscraper.TwitterApi;
import dev.seeight.twitterscraper.features.FeatureFetcher;
import io.javalin.Javalin;
import katworks.archive.ScrapeService;
import katworks.database.DatabaseHandler;
import katworks.database.WriteQueue;
import katworks.discord.DiscordMain;
import katworks.util.Config;
import katworks.web.WebServer;
import okhttp3.OkHttpClient;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import static katworks.discord.DiscordMain.jda;

public class Main {
    public static ArrayList<TwitterApi> scrapeAccounts = new ArrayList<>();
    public static TwitterApi api;
    public static Config config;
    public static final OkHttpClient CLIENT = new OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15,TimeUnit.SECONDS).build();
    public static WriteQueue writeQueue;
    public static final LocalDateTime startTime = LocalDateTime.now();
    public static Javalin webServer;
    public static ScrapeService scrapeService;

    public static void main(String[] args) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Cleaning up resources... closing files... saying goodbye...");
            scrapeService.shutdown(); //stop scrape service
            writeQueue.shutdown(); //stop write queue
            webServer.stop(); //stop webserver
            jda.shutdown(); //stop discord
            DatabaseHandler.shutdown();
        }));
        //check if config and account exists. if not, set it up with the needed content to fill, then exit.
        if (!Files.exists(Path.of("config.json"))) {
            Config.create();
            System.out.println("It appears that this is your first time running SandstArchive. ようこそ! Config created at config.json\n" +
                    "Fill in the x.com account information for at least one account with the account number 0. The 0th account is the main account used for manual scraping.");
            System.exit(0);
        }

        config = Config.read();
        config.ensureDirectories(); //create download directories if they do not exist.
        writeQueue = new WriteQueue(); //global write queue that prevents any locked database issues

        if (config.scrapingEnabled) {
            //start twitter-scraper-java
            for (TwitterApi account : scrapeAccounts) {
                account.page = FeatureFetcher.fetchTwitterPage(account.cookie, CLIENT, null);
                System.out.println(account.page.user.screenName + " logged into x.com");
            }
            api = scrapeAccounts.get(0);
            System.out.println("Successfully loaded " + scrapeAccounts.size() + " scraper account(s).");
        }

        if (!new File(config.databasePath).exists()) {
            DatabaseHandler.createDatabase(); //creates database with required schema.
        } else {
            System.out.println("おかえります! Welcome back to SandstArchive.");
        }

        if (config.discordEnabled) {
            new DiscordMain().start();
        }

        if (config.webEnabled) {
            WebServer.start();
        }

        scrapeService = new ScrapeService(); //service that runs scrapes for new content every 2 hours.
        if (config.scrapingEnabled) {
            scrapeService.start();
        }
    }
}
