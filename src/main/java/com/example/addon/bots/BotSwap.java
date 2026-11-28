package com.example.addon.bots;

import com.example.addon.AddonTemplate;
import com.example.addon.bots.real.BotSession;
import com.example.addon.bots.real.BotSessions;
import meteordevelopment.meteorclient.gui.GuiThemes;
import meteordevelopment.meteorclient.gui.tabs.Tabs;
import meteordevelopment.meteorclient.utils.Utils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;

/**
 * Вход в бота и возврат обратно БЕЗ перезахода вашего клиента.
 *
 * Боты остаются headless (своя физика, свои чанки, loop, mute — как раньше). Только на время, пока вы «внутри»,
 * бот перезаходит как настоящая клиентская сессия ({@link BotSession}); в неё подменяются мир, игрок
 * и менеджер в MinecraftClient, а ваша сессия паркуется и продолжает жить на сервере. После .bot back
 * сессия бота закрывается, и он снова заходит как headless-бот. Meteor и Baritone видят бота как mc.player.
 * Включённые модули Meteor запоминаются отдельно для каждого бота (см. {@link BotModules}).
 * Работает на offline-mode серверах.
 */
public final class BotSwap {
    private BotSwap() {}

    /** Сколько ждать, пока сессия бота зайдёт в игру (тики). */
    private static final int ENTER_TIMEOUT_TICKS = 20 * 40;

    private static final class Task {
        int left;
        final Runnable run;
        Task(int left, Runnable run) { this.left = left; this.run = run; }
    }

    private static final List<Task> TASKS = new ArrayList<>();

    private static String botNick;     // бот, в котором вы сейчас
    private static String botAddress;
    private static String originName;
    private static boolean busy;

    // Ожидание готовности сессии бота перед входом
    private static String waitNick;
    private static boolean waitGui;
    private static int waited;

    private static MinecraftClient mc() { return MinecraftClient.getInstance(); }

    public static boolean isInside() { return botNick != null; }

    public static boolean isInside(String nick) { return botNick != null && botNick.equalsIgnoreCase(nick); }

    public static String insideNick() { return botNick; }

    public static String originName() { return originName; }

    /** Вызывается каждый клиентский тик из BotManager. */
    public static void tick() {
        if (!TASKS.isEmpty()) {
            List<Task> due = new ArrayList<>();
            for (Task t : TASKS) {
                if (--t.left <= 0) due.add(t);
            }
            TASKS.removeAll(due);
            for (Task t : due) {
                try {
                    t.run.run();
                } catch (Throwable e) {
                    AddonTemplate.LOG.warn("[BotSwap] task failed", e);
                }
            }
        }

        if (waitNick != null) {
            pollEnter();
        } else if (botNick != null && !busy && !BotSessions.isEntered()) {
            // Вас вернуло из бота само (кик бота, обрыв): восстанавливаем модули и возвращаем бота в headless.
            say("бот " + botNick + " отключился, вы вернулись в свою сессию");
            leaveAndRestore();
        }
    }

    private static void after(int ticks, Runnable r) { TASKS.add(new Task(ticks, r)); }

    private static void say(String msg) {
        AddonTemplate.LOG.info("[BotSwap] {}", msg);
        MinecraftClient c = mc();
        c.execute(() -> {
            if (c.inGameHud != null) c.inGameHud.getChatHud().addMessage(Text.literal("§7[Bots] §f" + msg));
        });
    }

    // ---------------------------------------------------------------- meteor / baritone

    /**
     * .bot &lt;ник&gt; meteor — войти в бота (если ещё не внутри) и открыть Meteor от его имени.
     * Возвращает null при успехе, иначе текст ошибки.
     */
    public static String meteor(String nick) {
        if (busy) return "идёт переключение, подождите пару секунд";
        if (isInside(nick)) {
            // Команда выполняется из чата, а чат закрывается уже после неё и сбил бы GUI: открываем чуть позже.
            after(3, BotSwap::openGui);
            return null;
        }
        return enter(nick, true);
    }

    /** .bot &lt;ник&gt; baritone &lt;команда&gt; — выполнить команду Baritone за бота, в которого вы вошли. */
    public static String baritone(String nick, String command) {
        if (!isInside(nick)) {
            return "Baritone работает только за бота, в которого вы вошли: сначала .bot " + nick + " meteor";
        }
        return runBaritone(command);
    }

    /**
     * .bot chat &lt;ник&gt; ... для бота, в которого вы вошли: сообщение уходит от его имени,
     * а строки с префиксом Baritone (#...) выполняет Baritone.
     */
    public static String sendInside(String text) {
        MinecraftClient c = mc();
        if (c.player == null || c.getNetworkHandler() == null) return "вы ещё не зашли в мир";
        if (text == null || text.isBlank()) return "пустой текст";
        String p = BotBaritone.prefix();
        if (BotBaritone.available() && text.startsWith(p)) return runBaritone(text);
        if (text.startsWith("/")) c.getNetworkHandler().sendChatCommand(text.substring(1));
        else c.getNetworkHandler().sendChatMessage(text);
        return null;
    }

    private static String runBaritone(String command) {
        MinecraftClient c = mc();
        if (c.player == null || c.world == null) return "вы ещё не зашли в мир";
        return BotBaritone.run(BotBaritone.strip(command));
    }

    private static void openGui() {
        try {
            if (Utils.canOpenGui()) Tabs.get().getFirst().openScreen(GuiThemes.get());
        } catch (Throwable t) {
            AddonTemplate.LOG.warn("[BotSwap] open GUI failed", t);
        }
    }

    // ---------------------------------------------------------------- enter

    /** Войти в бота без открытия GUI. Возвращает null при успехе, иначе текст ошибки. */
    public static String enter(String nick) {
        return enter(nick, false);
    }

    /**
     * Начинает вход: headless-бот отключается, его ник занимает настоящая сессия, и как только она
     * зайдёт в игру, вы переключаетесь на неё (ваш клиент не перезаходит).
     * Возвращает null, если вход начат, иначе текст ошибки.
     */
    public static String enter(String nick, boolean openGui) {
        if (busy) return "идёт переключение, подождите пару секунд";
        if (botNick != null) return "вы уже внутри бота " + botNick + ": сначала .bot back";

        Bot bot = BotManager.INSTANCE.get(nick);
        if (bot == null) return "бот не найден: " + nick;

        MinecraftClient c = mc();
        String me = c.getSession().getUsername();
        if (me.equalsIgnoreCase(bot.name)) return "это ваш текущий ник";
        if (c.player == null || c.world == null || c.getNetworkHandler() == null) return "сначала зайдите на сервер или в мир";

        final String name = bot.name;
        final String addr = bot.address;
        busy = true;
        originName = me;
        botAddress = addr;
        waitNick = name;
        waitGui = openGui;
        waited = 0;

        // 1) освобождаем ник: headless-бот отключается
        BotManager.INSTANCE.suspend(name);

        // 2) немного позже ник занимает настоящая сессия
        after(10, () -> {
            String err = BotSessions.start(name, addr);
            if (err != null) rollback(name, err);
        });
        say("вхожу в бота " + name + " ...");
        return null;
    }

    /** Опрашивает сессию бота и, когда она в игре, переключает вас на неё. */
    private static void pollEnter() {
        final String nick = waitNick;
        if (++waited > ENTER_TIMEOUT_TICKS) {
            rollback(nick, "сессия бота не зашла в игру вовремя");
            return;
        }

        BotSession s = findSession(nick);
        if (s == null) return; // сессия ещё не создана (ждём освобождения ника)
        if (s.isFinished()) {
            rollback(nick, "бот не смог зайти (" + s.state + ")");
            return;
        }
        if (s.state != Bot.State.ONLINE) return;

        MinecraftClient c = mc();
        if (c.player == null || c.world == null || c.getNetworkHandler() == null) return;

        BotModules.rememberOrigin();
        String err = BotSessions.enter(nick);
        if (err != null) {
            BotModules.forgetOrigin();
            if (err.startsWith("бот ещё не в игре")) return; // ещё грузится, повторим на следующем тике
            rollback(nick, err);
            return;
        }

        final boolean gui = waitGui;
        waitNick = null;
        botNick = s.nick;
        busy = false;
        int n = 0;
        try {
            n = BotModules.applyForBot(s.nick);
        } catch (Throwable t) {
            AddonTemplate.LOG.warn("[BotSwap] apply modules failed", t);
        }
        say("вы в боте " + s.nick + " (модулей включено: " + n + "). Вернуться: .bot back. Baritone: .bot " + s.nick + " baritone <команда> или #команда в чате");
        if (gui) after(2, BotSwap::openGui);
    }

    private static BotSession findSession(String nick) {
        for (BotSession s : BotSessions.all()) {
            if (s.nick.equalsIgnoreCase(nick)) return s;
        }
        return null;
    }

    /** Вход не удался: закрываем сессию и возвращаем бота в headless. */
    private static void rollback(String nick, String why) {
        final String addr = botAddress;
        waitNick = null;
        botNick = null;
        BotSessions.stop(nick);
        BotModules.forgetOrigin();
        say("не удалось войти в бота " + nick + ": " + why);
        restoreHeadless(nick, addr);
    }

    /** Через полсекунды снова запускает бота как headless (пока ждём, ник занят закрывающейся сессией). */
    private static void restoreHeadless(String nick, String addr) {
        busy = true;
        after(30, () -> {
            String err = BotManager.INSTANCE.connect(nick, addr);
            if (err != null) say("не удалось вернуть бота " + nick + ": " + err);
            busy = false;
        });
    }

    // ---------------------------------------------------------------- back

    /** Возвращает null при успехе, иначе текст ошибки. */
    public static String back() {
        if (waitNick != null) return "идёт вход в бота, подождите пару секунд";
        if (busy) return "идёт переключение, подождите пару секунд";
        if (botNick == null) return "вы не внутри бота";
        leaveAndRestore();
        return null;
    }

    private static void leaveAndRestore() {
        final String nick = botNick;
        final String addr = botAddress;

        // Пока мы ещё внутри бота: сохранить его набор модулей.
        try {
            BotModules.saveBot(nick);
        } catch (Throwable t) {
            AddonTemplate.LOG.warn("[BotSwap] save modules failed", t);
        }

        BotSessions.leave();
        botNick = null;

        // Теперь вы снова в своём мире: вернуть ваши модули.
        try {
            BotModules.restoreOrigin();
        } catch (Throwable t) {
            AddonTemplate.LOG.warn("[BotSwap] restore modules failed", t);
        }

        // Сессия бота закрывается, бот снова становится headless (с физикой, как раньше).
        BotSessions.stop(nick);
        restoreHeadless(nick, addr);
        say("вы снова в своёй сессии, ваши модули восстановлены; бот " + nick + " снова зайдёт как headless");
    }
}
