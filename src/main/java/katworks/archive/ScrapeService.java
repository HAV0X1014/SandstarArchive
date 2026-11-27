package katworks.archive;

import dev.seeight.twitterscraper.TwitterApi;
import katworks.database.DatabaseHandler;
import katworks.discord.SendStatusMessage;
import katworks.impl.TwitterAccount;
import katworks.twitter.TwitterScraper;

import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.*;

import static katworks.Main.config;
import static katworks.Main.scrapeAccounts;

public class ScrapeService {
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    public ScrapeService() {
    }

    /**
     * Starts the scheduler for the account scrape loop. Interval is pulled from config.
     */
    public void start() {
        scheduler.scheduleWithFixedDelay(this::runGlobalScrape,0, config.checkIntervalHours, TimeUnit.HOURS);
    }

    public void shutdown() {
        scheduler.shutdown();
    }

    /**
     * The actual account scrape loop set to run at the interval set in start().
     */
    private void runGlobalScrape() {
        List<TwitterAccount> accountList = DatabaseHandler.getActiveAccounts();
        System.out.println("Scrape initiated at: " + new Date());
        if (config.discordEnabled) SendStatusMessage.sendMessage("Scrape initiated.");

        if (scrapeAccounts.isEmpty()) {
            System.err.println("No scraper accounts available!");
            return;
        }

        // Thread-safe queue containing all accounts to scrape
        ConcurrentLinkedQueue<TwitterAccount> targetsQueue = new ConcurrentLinkedQueue<>(accountList);
        // Thread-safe list for results
        List<String> results = new CopyOnWriteArrayList<>();

        // Create a thread pool with 1 thread per scraper account
        ExecutorService executor = Executors.newFixedThreadPool(scrapeAccounts.size());
        CountDownLatch latch = new CountDownLatch(scrapeAccounts.size());

        for (TwitterApi scraper : scrapeAccounts) {
            executor.submit(() -> {
                try {
                    // Each worker pulls target accounts until the queue is empty
                    TwitterAccount account;
                    while ((account = targetsQueue.poll()) != null) {
                        try {
                            System.out.println("[" + scraper.page.user.screenName + "] Checking " + account.screenName);

                            int newPostAmount = TwitterScraper.scrapeByAccount(account, scraper);

                            if (newPostAmount > 0) {
                                results.add(account.screenName + ": " + newPostAmount);
                            }
                        } catch (Exception e) {
                            System.err.println("Failed to scrape " + account.screenName + " with " + scraper.page.user.screenName);
                            e.printStackTrace();
                        }

                        // Per-scraper delay to prevent rate limits
                        try {
                            Thread.sleep(3000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        try {
            // Wait for all scraper threads to finish
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            executor.shutdown();
        }

        // Build the Discord summary message
        StringBuilder discordStatusUpdate = new StringBuilder("Accounts checked:\n```");
        for (String line : results) {
            discordStatusUpdate.append("\n").append(line);
        }
        discordStatusUpdate.append("\n```");

        System.out.println("Scrape cycle complete. Next scrape in " + config.checkIntervalHours + " hours.");
        SendStatusMessage.sendMessage(discordStatusUpdate.toString());
    }
}
