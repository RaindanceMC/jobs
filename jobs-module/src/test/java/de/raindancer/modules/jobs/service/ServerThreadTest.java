package de.raindancer.modules.jobs.service;

import de.raindancer.core.data.store.YamlStore;
import de.raindancer.core.platform.log.Log;
import de.raindancer.core.social.economy.Currency;
import de.raindancer.core.social.economy.Economies;
import de.raindancer.core.social.economy.Economy;
import de.raindancer.core.social.economy.EconomyResult;
import de.raindancer.core.social.economy.Money;
import de.raindancer.core.testkit.TestDatabases;
import de.raindancer.core.ui.messages.Messages;
import de.raindancer.modules.jobs.JobsSettings;
import de.raindancer.modules.jobs.OrderSettings;
import de.raindancer.modules.jobs.QuestSettings;
import de.raindancer.modules.jobs.model.Goal;
import de.raindancer.modules.jobs.model.Order;
import de.raindancer.modules.jobs.model.Quest;
import de.raindancer.modules.jobs.model.QuestTask;
import de.raindancer.modules.jobs.store.GoalBook;
import de.raindancer.modules.jobs.store.JobsDatabase;
import de.raindancer.modules.jobs.store.OrderBook;
import de.raindancer.modules.jobs.store.PausableDatabase;
import de.raindancer.modules.jobs.store.QuestBook;
import de.raindancer.modules.jobs.store.QuestCatalogue;
import de.raindancer.modules.jobs.store.TemplateCatalogue;
import de.raindancer.modules.jobs.store.WorkCatalogue;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the server's threads call never asks the database and never waits for it, however long it takes to answer.
 * {@code world} stands for the thread running the world, {@code async} for the threads the database work is on.
 */
@Tag("database")
class ServerThreadTest {

    private static final long NOON = 20_000L * Duration.ofDays(1).toMillis() + Duration.ofHours(12).toMillis();

    @TempDir
    Path folder;

    private final Server server = mock(Server.class);
    private final Messages messages = mock(Messages.class);
    private final Player player = mock(Player.class);
    private final UUID ana = UUID.randomUUID();
    private final Map<UUID, Money> paid = new ConcurrentHashMap<>();
    private final AtomicInteger payments = new AtomicInteger();
    private final ExecutorService world = Executors.newSingleThreadExecutor();
    private final ExecutorService async = Executors.newFixedThreadPool(4);
    private Thread worldThread;
    private PausableDatabase database;
    private QuestService quests;
    private OrderService orders;
    private GoalService goals;

    private final class Bank implements Economy {
        public String name() {
            return "bank";
        }

        public Currency currency() {
            return Currency.DEFAULT;
        }

        public boolean hasAccount(UUID id) {
            return true;
        }

        public Money balance(UUID id) {
            return Money.of(1_000);
        }

        public EconomyResult deposit(UUID id, Money amount, String reason) {
            payments.incrementAndGet();
            paid.merge(id, amount, Money::plus);
            return EconomyResult.done(amount, paid.get(id));
        }

        public EconomyResult withdraw(UUID id, Money amount, String reason) {
            return EconomyResult.done(amount, Money.ZERO);
        }

        public EconomyResult transfer(UUID from, UUID to, Money amount, String reason) {
            return deposit(to, amount, reason);
        }
    }

    @BeforeEach
    void start() throws Exception {
        Economies.provide(mock(org.bukkit.plugin.Plugin.class), new Bank());
        when(player.getUniqueId()).thenReturn(ana);
        when(player.isOnline()).thenReturn(true);
        when(server.getPlayer(ana)).thenReturn(player);
        when(server.getOnlinePlayers()).thenAnswer(call -> List.of());
        OfflinePlayer offline = mock(OfflinePlayer.class);
        when(offline.getUniqueId()).thenReturn(ana);
        when(offline.getLastSeen()).thenReturn(NOON);
        when(server.getOfflinePlayers()).thenReturn(new OfflinePlayer[]{offline});
        worldThread = world.submit(Thread::currentThread).get();
        database = new PausableDatabase(TestDatabases.open(folder.resolve("jobs.db"), JobsDatabase.SCHEMA));

        QuestCatalogue catalogue = new QuestCatalogue(yaml("quests.yml"), () -> shipped("""
                quests:
                  zombies: { task: kill, things: [ zombie ], amount: 10, pay: 100 }
                """));
        catalogue.reload();
        QuestBook questBook = new QuestBook(database);
        questBook.load();
        quests = new QuestService(server, catalogue, questBook, messages, Log.of("jobs"), () -> NOON, ZoneOffset.UTC,
                new Random(5), new QuestSettings(true, 3, 2, "5000", 35, 60, 8, 25, 100, true, 1));
        quests.finishOn(async);

        WorkCatalogue works = new WorkCatalogue(yaml("orders.yml"), () -> shipped("""
                work:
                  zombies: { name: Zombies, task: kill, things: [ zombie ], value: 8, rate: 150, hardness: 0.05 }
                """));
        works.reload();
        OrderBook orderBook = new OrderBook(database);
        orderBook.load();
        orders = new OrderService(server, works, orderBook, messages, Log.of("jobs"), () -> NOON, ZoneOffset.UTC,
                new Random(5), OrderSettings.DEFAULTS);
        orders.threads(async, (who, task) -> task.run());

        TemplateCatalogue templates = new TemplateCatalogue(yaml("jobs.yml"), () -> shipped("""
                goals:
                  fishing: { kind: fish, items: [ cod ], start: 10, least: 10, most: 1000, days: 5 }
                """));
        templates.reload();
        GoalBook goalBook = new GoalBook(database);
        goalBook.load();
        goals = new GoalService(server, templates, goalBook, messages, Log.of("jobs"), () -> NOON, new Random(7),
                new JobsSettings(1, 100, 30, "0", "", true, true, 100));
        goals.finishOn(async);
    }

    @AfterEach
    void stop() throws Exception {
        database.resume();
        world.shutdownNow();
        async.shutdown();
        assertThat(async.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        database.close();
        Economies.clear();
    }

    private YamlStore yaml(String name) {
        return new YamlStore(folder.resolve(name));
    }

    private static ByteArrayInputStream shipped(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    /** On the world's thread, which must come back while the database hangs and must not have asked the database itself. */
    private void onWorld(Runnable task) throws Exception {
        database.forgetWhoAsked();
        Future<?> running = world.submit(task);
        try {
            running.get(20, TimeUnit.SECONDS);
        } catch (TimeoutException waiting) {
            throw new AssertionError("the world's thread waits at " + List.of(worldThread.getStackTrace()), waiting);
        }
        assertThat(database.wasAskedBy(worldThread)).as("the world's thread asked the database").isFalse();
    }

    /** Runs {@code work} off the world's thread and stops it in the middle of its database work. */
    private Future<?> stuck(Runnable work) throws Exception {
        database.pause();
        Future<?> running = async.submit(work);
        database.awaitSomebodyWaiting();
        return running;
    }

    private static void eventually(java.util.function.BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 1_000 && !done.getAsBoolean(); i++) {
            Thread.sleep(5);
        }
        assertThat(done.getAsBoolean()).isTrue();
    }

    private void takeOrder() {
        assertThat(orders.accept(player, orders.ask(ana, Money.of(100_000)).offer())).isTrue();
    }

    @Test
    @DisplayName("kills count for a quest and an order while the minute's work waits for the database")
    void countsWhileTheMinuteIsStuck() throws Exception {
        quests.today(ana);
        takeOrder();
        Future<?> minute = stuck(() -> {
            orders.tick();
            quests.tick();
        });

        onWorld(() -> {
            quests.progress(player, QuestTask.KILL, "ZOMBIE", 1);
            orders.progress(player, QuestTask.KILL, "ZOMBIE", 1);
        });

        assertThat(quests.shown(ana).quests().getFirst().progress()).isEqualTo(1);
        assertThat(orders.current(ana).orElseThrow().progress()).isEqualTo(1);
        database.resume();
        minute.get(10, TimeUnit.SECONDS);
        assertThat(quests.shown(ana).quests().getFirst().progress()).isEqualTo(1);
        assertThat(orders.current(ana).orElseThrow().progress()).isEqualTo(1);
    }

    @Test
    @DisplayName("a quest and an order finished while the database hangs are paid once it answers, once each")
    void finishesLater() throws Exception {
        int quest = quests.today(ana).quests().getFirst().amount();
        takeOrder();
        int order = orders.current(ana).orElseThrow().units();
        database.pause();

        onWorld(() -> {
            quests.progress(player, QuestTask.KILL, "ZOMBIE", quest);
            quests.progress(player, QuestTask.KILL, "ZOMBIE", 1);
            orders.progress(player, QuestTask.KILL, "ZOMBIE", order - 1);
            orders.progress(player, QuestTask.KILL, "ZOMBIE", 1);
            orders.progress(player, QuestTask.KILL, "ZOMBIE", 1);
        });
        assertThat(payments).hasValue(0);
        database.resume();

        eventually(() -> quests.shown(ana).quests().getFirst().state() == Quest.State.PAID
                && orders.current(ana).orElseThrow().state() == Order.State.PAID && payments.get() >= 2);
        async.submit(() -> {
            quests.tick();
            orders.tick();
        }).get(10, TimeUnit.SECONDS);
        assertThat(payments).hasValue(2);
    }

    @Test
    @DisplayName("somebody whose day and order are not read yet is read off the world's thread, and then counts")
    void readsUnknownPlayersElsewhere() throws Exception {
        quests.today(ana);
        takeOrder();
        quests.release(ana);
        orders.release(ana);
        database.pause();

        onWorld(() -> {
            assertThat(orders.current(ana)).isEmpty();
            assertThat(orders.rerollsLeft(ana)).isPositive();
            assertThat(quests.shown(ana).quests()).isEmpty();
            assertThat(quests.rerollsLeft(ana)).isEqualTo(1);
            quests.progress(player, QuestTask.KILL, "ZOMBIE", 2);
        });
        database.resume();

        eventually(() -> orders.current(ana).isPresent()
                && quests.shown(ana).quests().stream().anyMatch(quest -> quest.progress() == 2));
    }

    @Test
    @DisplayName("the catch that fills a goal hands the payout on, and the board draws its reward from memory")
    void goals() throws Exception {
        goals.tick();
        Goal goal = goals.goals().getFirst();
        ItemStack fish = mock(ItemStack.class);
        when(fish.getType()).thenReturn(Material.COD);
        when(fish.getAmount()).thenReturn(goal.amount());
        database.pause();

        onWorld(() -> {
            goals.reward();
            goals.caught(player, fish);
            goals.caught(player, fish);
        });
        assertThat(payments).hasValue(0);
        database.resume();

        eventually(() -> payments.get() > 0 && goals.goals().stream().anyMatch(each -> each.number() != goal.number()));
        assertThat(payments).hasValue(1);
        onWorld(() -> assertThat(goals.reward()).isPresent());
    }
}
