package net.runelite.client.plugins.prayerHelpJ;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Prayer Help J's own log file (one per client session, in ~/.runelite/prayerhelpj/). Writing never blocks the caller:
 * add() only drops the line into a bounded in-memory queue (and counts it as dropped if the queue is ever full); a
 * background daemon thread does all the disk I/O, flushing whenever it catches up (about every 250 ms at most).
 */
final class PrayerHelpJFileLog
{
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

	private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(50_000);
	private final AtomicLong dropped = new AtomicLong();
	private final File file;
	private volatile boolean running;
	private Thread thread;

	PrayerHelpJFileLog(File dir)
	{
		this.file = new File(dir, "prayerhelpj-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".log");
	}

	File file() { return file; }

	void start()
	{
		running = true;
		thread = new Thread(this::run, "prayerHelpJ-filelog");
		thread.setDaemon(true);
		thread.start();
	}

	/** Never blocks: queues the line with a wall-clock timestamp, or counts it as dropped if the queue is full. */
	void add(String line)
	{
		if (!running) return;
		if (!queue.offer(LocalTime.now().format(TIME) + " " + line)) dropped.incrementAndGet();
	}

	/** Stops the writer after it has written everything already queued (waits at most 2 s). */
	void stop()
	{
		running = false;
		Thread t = thread;
		if (t != null)
		{
			t.interrupt();
			try { t.join(2000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
		}
	}

	private void run()
	{
		BufferedWriter w = null;
		try
		{
			while (running || !queue.isEmpty())
			{
				String s;
				try { s = queue.poll(250, TimeUnit.MILLISECONDS); }
				catch (InterruptedException ie) { s = queue.poll(); }
				if (s == null)
				{
					if (w != null) w.flush();
					continue;
				}
				if (w == null)
				{
					File dir = file.getParentFile();
					if (dir != null) dir.mkdirs();
					w = new BufferedWriter(new FileWriter(file, true));
				}
				w.write(s);
				w.newLine();
				String more;
				for (int n = 0; n < 1000 && (more = queue.poll()) != null; n++)
				{
					w.write(more);
					w.newLine();
				}
				long d = dropped.getAndSet(0);
				if (d > 0)
				{
					w.write("... " + d + " line(s) dropped: queue was full");
					w.newLine();
				}
				w.flush();
			}
		}
		catch (IOException e)
		{
			running = false;   // can't write: stop quietly, the client log still has everything but STATE lines
		}
		finally
		{
			if (w != null)
			{
				try { w.flush(); w.close(); } catch (IOException ignored) { }
			}
		}
	}
}
