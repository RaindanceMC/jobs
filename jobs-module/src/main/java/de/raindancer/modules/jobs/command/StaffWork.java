package de.raindancer.modules.jobs.command;

import de.raindancer.core.platform.util.Scheduling;
import de.raindancer.modules.jobs.JobsServices;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** What staff commands ask of the database. */
final class StaffWork {

    private StaffWork() {
    }

    /**
     * Database work for a staff command, off the server's threads, and what it says once done: on the player's own
     * thread. The console and RCON only collect what is said while the command runs, so for them the command waits
     * for the work (a moment; it is a staff command) rather than answering into nothing.
     */
    static <T> void run(JobsServices live, CommandSender sender, Supplier<T> work, Consumer<T> say) {
        if (sender instanceof Player player) {
            Scheduling.async(live.plugin(), () -> {
                T done = work.get();
                Scheduling.entity(live.plugin(), player, () -> say.accept(done));
            });
            return;
        }
        CompletableFuture<T> done = new CompletableFuture<>();
        Scheduling.async(live.plugin(), () -> {
            try {
                done.complete(work.get());
            } catch (RuntimeException failed) {
                done.completeExceptionally(failed);
            }
        });
        try {
            say.accept(done.get(15, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException failed) {
            live.messages().send(sender, "jobs.not-saved");
        }
    }
}
