package net.runelite.client.plugins.prayerHelpJ;

import com.google.inject.Provides;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Actor;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.EquipmentInventorySlot;
import net.runelite.api.Hitsplat;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.MenuEntry;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.Player;
import net.runelite.api.Prayer;
import net.runelite.api.Projectile;
import net.runelite.api.Skill;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.GraphicChanged;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.InteractingChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import net.runelite.api.events.ProjectileMoved;
import net.runelite.client.RuneLite;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.input.KeyListener;
import net.runelite.client.input.KeyManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.plugins.autoBossCore.combat.ClickRouter;
import net.runelite.client.plugins.autoBossCore.combat.Prayers;

import javax.inject.Inject;
import java.io.File;
import org.slf4j.helpers.MessageFormatter;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * prayerHelpJ -- an Inferno prayer helper covering two very different kinds of attacker.
 * <p>
 * Jad (JalTok-Jad): its style VARIES per attack, so it is handled REACTIVELY -- when a Jad plays its magic
 * attack animation (rears up, 7592) pray Magic, its ranged attack animation (slams its feet, 7593) pray
 * Missiles. Jad's long wind-up means the animation leads the hit, so reacting in time works.
 * <p>
 * Jal-Xil (ranger) / Jal-Zek (mager) "set" switching. Style is FIXED (Xil = Missiles, Zek = Magic), both attack
 * every 4 ticks. You turn on the overhead for the FIRST mob yourself and attack it. On that mob's first attack
 * aimed at you, it becomes the first mob: from then on your starting prayer is up ONLY on its attack ticks
 * (T, T+4, T+8 ...) and the other prayer is up on every tick in between, which covers the second mob without
 * tracking it. A click is active the next tick, so the other prayer is clicked on T (up T+1) and the starting
 * prayer on T+3 (up T+4). If a Xil and Zek attack on the same tick, magic wins. Xil dies -> mage only;
 * Zek dies -> range only. Jad wins any tick it needs a prayer.
 * <p>
 * All targeting is by id OR name (case-insensitive) so new variants are covered.
 */
@PluginDescriptor(
	name = "Prayer Help J",
	description = "Inferno prayer helper: reacts to Jad's attack animation, and switches prayers for a Jal-Xil / Jal-Zek set.",
	tags = {"prayer", "protect", "overhead", "jad", "jaltok", "jal-xil", "jal-zek", "inferno", "helper"},
	enabledByDefault = false
)
@Slf4j
public class PrayerHelpJPlugin extends Plugin implements KeyListener
{
	// ---- Jad (JalTok-Jad): style VARIES per attack -> read the animation and react (Jad has a wind-up). ----
	private static final int[] JAD_IDS = { 7700, 7704, 10623 };
	private static final String JAD_NAME = "JalTok-Jad";
	private static final int[] MAGE_ANIMS  = { 7592 };   // JalTok-Jad magic attack (rears up)
	private static final int[] RANGE_ANIMS = { 7593 };   // JalTok-Jad ranged attack (slams feet)

	// ---- Jal-Xil (ranger) / Jal-Zek (mager): style is FIXED -> set switching on the first mob's 4-tick cycle. ----
	private static final int[] XIL_IDS = { 7698, 7702 };   // Jal-Xil  -> always Protect from Missiles
	private static final String XIL_NAME = "Jal-Xil";
	private static final int XIL_RANGE_ANIM = 7605;        // its ranged attack -- the cadence anchor
	private static final int[] ZEK_IDS = { 7699, 7703 };   // Jal-Zek  -> always Protect from Magic
	private static final String ZEK_NAME = "Jal-Zek";
	private static final int ZEK_MAGE_ANIM = 7610;         // its magic attack -- the cadence anchor
	private static final int XIL_RANGE_PROJECTILE = 1376;  // Jal-Xil ranged projectile (timing logger only)
	private static final int ZEK_MAGE_PROJECTILE  = 1374;  // Jal-Zek magic projectile  (timing logger only)

	private static final int ATTACK_PERIOD = 4;   // both ranger and mager attack every 4 ticks
	private static final int DEATH_GRACE_TICKS = 2 * 4;   // after a Xil/Zek death, keep switching 2 more cycles before holding the survivor's prayer
	private static final int PRAY_DELAY = 2;      // measured: a Jad hit lands at animation+3, and a click is active the next tick, so click at animation+2

	@Inject private Client client;
	@Inject private ClickRouter router;
	@Inject private KeyManager keyManager;
	@Inject private PrayerHelpJConfig config;
	@Inject private OverlayManager overlayManager;
	@Inject private PrayerHelpJOverlay overlay;

	/** Whether the helper is armed. Nothing is prayed while this is false. */
	private boolean flicking = false;


	// Jad: scheduled overhead activations keyed by the tick to click the prayer ON (PRAY_DELAY after the
	// animation). Two Jads scheduled for the same tick with different styles resolve to magic (never eat magic).
	private final Map<Integer, Prayer> pending = new HashMap<>();

	// ---- Xil/Zek set switching. "First mob" = the one whose style matches the overhead you turned on. ----
	private NPC primary = null;              // the first mob (null = not switching)
	private Prayer primaryStyle = null;      // your starting prayer: up only on the first mob's attack ticks
	private Prayer otherStyle = null;        // the other prayer: up on every tick in between
	private int anchor = -1;                 // tick of the first mob's last attack animation
	private int lastSwitchClickTick = -1;    // at most one switching click per tick
	private Prayer lastSwitchClicked = null;
	private int jadClickTick = -1;           // a Jad prayer was clicked this tick -> Jad wins, no switching click
	private int lastZekAttackTick = -1;      // same-tick rule: a Zek attacking you on the first mob's tick -> magic
	private NPC lastZekAttacker = null;
	private int deathSeenTick = -1;          // first tick a Xil or Zek was seen dead while switching (-1 = none)
	private Prayer hold = null;              // after the grace: the survivor's prayer, kept up every tick (Xil dead -> mage, Zek dead -> range)
	private int primaryKind = 0, otherKind = 0, holdKind = 0;   // K_* kinds of the first mob, its partner, and the held survivor
	private int firstExpectTick = -1;        // lock-on start: tick the first mob's first attack is expected (lock-on + 2)
	private boolean firstChecked = false;
	private boolean awaitingFirst = false;   // lock-on start: HOLD the first mob's prayer until its first attack is seen
	private int lockOnTick = -1;             // tick the first mob locked on to you

	@Inject private PrayerHelpJTestOverlay testOverlay;

	/** Own log file (~/.runelite/prayerhelpj/), written by a background thread so logging never blocks the client thread. */
	private PrayerHelpJFileLog fileLog;

	/** Written at startup so every log says which code produced it. Bump when the plugin changes. */
	private static final String BUILD = "zuk-sets v2 (2026-12-09): hold first mob's prayer from lock-on until its first attack, then switch; GO hidden while holding; GO shown for the Eye of Ayak only; timer rule + weapon hit delay logged only";

	// ---- Diagnostics (file): click verification, manual-vs-plugin prayer clicks, lag ----
	private static final class ClickCheck
	{
		final Prayer prayer; final int tick; boolean missedOnce;
		ClickCheck(Prayer prayer, int tick) { this.prayer = prayer; this.tick = tick; }
	}
	private final List<ClickCheck> clickChecks = new ArrayList<>();
	private final Map<Integer, Integer> pluginPrayerClicks = new HashMap<>();   // prayer widget id -> tick the plugin clicked it
	private long lastTickNanos = 0;

	/** Projectiles already logged (first sight = launch tick), so the timing logger prints each once. */
	private final Set<Projectile> seenProjectiles = new HashSet<>();

	/** Whether the helper is armed -- read by the overlay. */
	boolean isFlicking() { return flicking; }

	@Provides
	PrayerHelpJConfig provideConfig(ConfigManager cm)
	{
		return cm.getConfig(PrayerHelpJConfig.class);
	}

	@Override
	protected void startUp()
	{
		keyManager.registerKeyListener(this);
		overlayManager.add(overlay);
		overlayManager.add(testOverlay);
		fileLog = new PrayerHelpJFileLog(new File(RuneLite.RUNELITE_DIR, "prayerhelpj"));
		fileLog.start();
		out("prayerHelpJ: started, writing its own log to {}", fileLog.file().getAbsolutePath());
		out("prayerHelpJ: BUILD {}", BUILD);
	}

	@Override
	protected void shutDown()
	{
		flicking = false;
		pending.clear();
		primary = null; primaryStyle = null; otherStyle = null; anchor = -1;
		deathSeenTick = -1; hold = null;
		primaryKind = 0; otherKind = 0; holdKind = 0; firstExpectTick = -1;
		awaitingFirst = false; lockOnTick = -1;
		keyManager.unregisterKeyListener(this);
		overlayManager.remove(overlay);
		overlayManager.remove(testOverlay);
		if (fileLog != null) { fileLog.stop(); fileLog = null; }
		tracks.clear();
		preds.clear();
		lastFireOn.clear();
		lastYouAnimTick = -1;
		lastMyFireTick = -100;
	}

	@Subscribe
	public void onAnimationChanged(AnimationChanged event)
	{
		try { onAnimationChangedImpl(event); }
		catch (Throwable t) { reportError("onAnimationChanged", t); }
	}

	private void onAnimationChangedImpl(AnimationChanged event)
	{
		logXilZekAnim(event);   // always-on timing logger (runs before the flicking gate, no F8 needed)
		logZukAnim(event);      // Zuk's own attacks, for context
		testTrackAnim(event);   // always-on tag-timing test logger + cycle tracking for the test overlay

		if (!flicking) return;

		Actor actor = event.getActor();
		if (!(actor instanceof NPC)) return;
		NPC npc = (NPC) actor;

		int anim;
		try { anim = npc.getAnimation(); } catch (Throwable t) { return; }

		if (isJad(npc))
		{
			// Jad: its wind-up leads the hit. Schedule the overhead PRAY_DELAY ticks after the animation so it is
			// up on the hit tick; onGameTick clicks it on at that tick and leaves it on (a later style swaps it).
			Prayer want = jadPrayerForAnim(anim);
			if (want == null) return;   // not a magic/ranged attack animation (melee / idle / move)
			if (!targetingMe(npc)) return;   // only pre-pray a Jad whose attack is aimed at us

			int fire = client.getTickCount() + PRAY_DELAY;
			// Same click tick for two Jads of different styles -> magic wins (never eat a magic hit).
			if (pending.get(fire) == Prayer.PROTECT_FROM_MAGIC && want == Prayer.PROTECT_FROM_MISSILES) return;
			pending.put(fire, want);
			return;
		}

		// ---- Set switching: Jal-Xil (range) / Jal-Zek (mage) ----
		int kind = kindOf(npc);
		if (kind == K_NONE || !isSetAttackAnim(kind, anim)) return;
		int now = client.getTickCount();
		Actor tgt = npc.getInteracting();
		boolean atMe = tgt == null || tgt == client.getLocalPlayer();   // null can flicker on the attack tick; the glyph is not us
		if (kind == K_ZEK && atMe) { lastZekAttackTick = now; lastZekAttacker = npc; }

		if (primary == null)
		{
			// Normally switching already started at lock-on (startOnLockOn). Fallback if that was missed: the first set
			// mob attacking you starts it -- no manual overhead needed.
			if (!atMe || !pairAlive(kind)) return;
			if (kind == K_XIL && lastZekAttackTick == now && lastZekAttacker != null)
				setPrimary(lastZekAttacker, K_ZEK, now, -1, "Zek attacked on the same tick -> magic");
			else
				setPrimary(npc, kind, now, -1, "first attack on you (lock-on not seen)");
		}
		else if (npc == primary)
		{
			if (awaitingFirst)
			{
				if (!atMe) return;   // still holding: only its first attack ON YOU ends the hold
				awaitingFirst = false;
				out("prayerHelpJ: SET first mob {} first attack seen at tick {} (lock-on {} + {}) -- hold over, switching: {} on its attack ticks from here, {} in between",
					tag(npc), now, lockOnTick, now - lockOnTick, nameOf(primaryStyle), nameOf(otherStyle));
			}
			if (!firstChecked && lockOnTick >= 0)
			{
				firstChecked = true;
				out("prayerHelpJ: T CHECK first mob {} first attack at tick {} = lock-on + {}: timer rule predicted {} -> {} (log only; the hold covered it either way)",
					tag(npc), now, now - lockOnTick, firstExpectTick < 0 ? "? (timer unknown)" : String.valueOf(firstExpectTick),
					firstExpectTick < 0 ? "n/a" : (now == firstExpectTick ? "MATCH" : "MISS by " + (now - firstExpectTick)));
			}
			anchor = now;   // re-sync on every attack it makes (any target), so the cycle never drifts
			if (primaryKind == K_XIL && lastZekAttackTick == now && lastZekAttacker != null)
				setPrimary(lastZekAttacker, K_ZEK, now, -1, "Zek attacked on the same tick -> magic");
		}
		else if (primaryKind == K_XIL && kind == K_ZEK && atMe && anchor == now)
		{
			setPrimary(npc, K_ZEK, now, -1, "Zek attacked on the same tick -> magic");
		}
		else return;   // the second mob: ignored -- the other prayer already covers it in the gaps
		drive(now);
	}

	@Subscribe
	public void onGameTick(GameTick e)
	{
		try { onGameTickImpl(e); }
		catch (Throwable t) { reportError("onGameTick", t); }
	}

	private void onGameTickImpl(GameTick e)
	{
		int tickNow = client.getTickCount();
		long nowNanos = System.nanoTime();
		if (lastTickNanos != 0)
		{
			long gapMs = (nowNanos - lastTickNanos) / 1_000_000;
			if (gapMs > 900) fileOnly("prayerHelpJ: T LAG " + gapMs + " ms between ticks " + (tickNow - 1) + " and " + tickNow);
		}
		lastTickNanos = nowNanos;
		verifyClicks(tickNow);            // did last tick's prayer clicks actually take?
		pollMyAttack(tickNow);            // second cooldown signal (always on)
		if (flicking) logState(tickNow);  // one STATE line per tick to the file while a set is around
		if (!flicking)
		{
			if (!pending.isEmpty()) pending.clear();
			if (primary != null) clearPrimary("disarmed (F8)");
			hold = null;
			holdKind = K_NONE;
			return;
		}
		int now = client.getTickCount();

		// Jad: fire the overhead scheduled for this tick. Jad wins -- nothing else clicks a prayer this tick.
		Prayer due = pending.remove(now);
		pending.keySet().removeIf(k -> k < now);
		if (due != null) { wantPrayer(due); jadClickTick = now; return; }

		// Count live (not dying) set mobs by kind -- isDead() is true from the killing blow, before the despawn.
		int[] cnt = new int[K_COUNT];
		boolean primaryAlive = false;
		for (NPC n : client.getNpcs())
		{
			if (n == null || n.isDead()) continue;
			int k = kindOf(n);
			if (k == K_NONE) continue;
			cnt[k]++;
			if (n == primary) primaryAlive = true;
		}

		if (primary == null)
		{
			holdSurvivor(now, cnt);
			return;
		}

		// Death rules: when one kind of the pair dies, keep switching DEATH_GRACE_TICKS more (2 cycles, in case the death
		// read was wrong), then stop and HOLD the survivor's prayer every tick (Xil dead -> mage, Zek dead -> range).
		int a = cnt[primaryKind], b = cnt[otherKind];
		if (a == 0 || b == 0)
		{
			int deadKind = a == 0 ? primaryKind : otherKind;
			int survKind = a > 0 ? primaryKind : (b > 0 ? otherKind : K_NONE);
			if (deathSeenTick < 0)
			{
				deathSeenTick = now;
				out("prayerHelpJ: SET {} dead at tick {} -- keep switching until tick {}, then hold {}", kindName(deadKind),
					now, now + DEATH_GRACE_TICKS, survKind == K_NONE ? "nothing" : nameOf(styleOfKind(survKind)));
			}
			if (now - deathSeenTick >= DEATH_GRACE_TICKS)
			{
				clearPrimary(survKind == K_NONE ? "none of the pair left" : kindName(deadKind) + " dead -> holding " + nameOf(styleOfKind(survKind)));
				hold = survKind == K_NONE ? null : styleOfKind(survKind);
				holdKind = survKind;
				holdSurvivor(now, cnt);
				return;
			}
		}
		else if (deathSeenTick >= 0)
		{
			out("prayerHelpJ: SET both alive again at tick {} -- death grace cancelled", now);
			deathSeenTick = -1;
		}

		if (!primaryAlive && a > 0 && b > 0)
		{
			clearPrimary("first mob died while another of its kind is alive -- the next lock-on picks again");
			return;
		}
		drive(now);   // during the grace this keeps switching on the last known timing
	}

	/**
	 * After a death: keep the survivor's prayer up EVERY tick (re-click if anything leaves the wrong one up), not just
	 * once -- a single click was skipped while a switching click to the other prayer was still landing (log 60536).
	 * Released when the survivor is gone, a new pair starts switching, or F8 is pressed.
	 */
	private void holdSurvivor(int now, int[] cnt)
	{
		if (hold == null) return;
		if (holdKind == K_NONE || cnt[holdKind] == 0)
		{
			out("prayerHelpJ: HOLD released at tick {} -- no {} left", now, kindName(holdKind));
			hold = null;
			holdKind = K_NONE;
			return;
		}
		if (jadClickTick == now || pending.containsKey(now)) return;   // Jad wins this tick
		if (client.isPrayerActive(hold)) return;
		if (lastSwitchClickTick == now) return;                          // one click per tick
		if (lastSwitchClickTick == now - 1 && lastSwitchClicked == hold) return;   // that click is still landing
		if (wantPrayer(hold))
		{
			lastSwitchClickTick = now;
			lastSwitchClicked = hold;
			out("prayerHelpJ: HOLD {} CLICK at tick {} -> up tick {}", nameOf(hold), now, now + 1);
		}
	}

	/**
	 * Set switching: the first mob's prayer up ONLY on its attack ticks (anchor, anchor+4, ...), the other prayer on
	 * every tick in between. A click is active the NEXT tick, so this picks the prayer for now+1. At most one click per
	 * tick, and never re-clicks a prayer still waiting to come up (a second click would toggle it off). Keeps switching
	 * on the last known timing even if the first mob turns to something else.
	 */
	private void drive(int now)
	{
		if (primary == null) return;
		if (jadClickTick == now || pending.containsKey(now)) return;   // Jad wins this tick
		if (lastSwitchClickTick == now) return;
		if (deathSeenTick >= 0 && now - deathSeenTick >= DEATH_GRACE_TICKS) return;   // grace over: holding, not switching
		boolean attackNext = awaitingFirst || Math.floorMod(now + 1 - anchor, ATTACK_PERIOD) == 0;
		Prayer want = attackNext ? primaryStyle : otherStyle;
		if (client.isPrayerActive(want)) return;
		if (lastSwitchClickTick == now - 1 && lastSwitchClicked == want) return;
		if (wantPrayer(want))
		{
			lastSwitchClickTick = now;
			lastSwitchClicked = want;
			out("prayerHelpJ: SET {} CLICK at tick {} -> up tick {} ({})", nameOf(want), now, now + 1,
				awaitingFirst ? "holding until the first mob's first attack" : (attackNext ? "first mob attacks then" : "gap"));
		}
	}

	/**
	 * Second cooldown signal: your Ayak attack animation (re)starting. Back-to-back attacks restart the SAME animation,
	 * which fires no AnimationChanged event, so this polls the animation frame each tick and treats a reset as an attack.
	 * Logs when it catches an attack the graphic signal missed.
	 */
	private void pollMyAttack(int now)
	{
		Player me = client.getLocalPlayer();
		if (me == null) return;
		int anim = me.getAnimation(), frame = me.getAnimationFrame();
		boolean restarted = anim == AYAK_ANIM && (lastPolledAnim != AYAK_ANIM || frame < lastPolledFrame);
		lastPolledAnim = anim;
		lastPolledFrame = frame;
		if (!restarted || weaponId() != AYAK_ID) return;
		if (lastMyFireTick >= now - 1) return;   // the graphic signal already caught this attack (this tick or last)
		Actor tgt = me.getInteracting();
		lastMyFireTick = now;
		lastMyFireTarget = tgt;
		if (tgt instanceof NPC && isLogged((NPC) tgt))
			out("prayerHelpJ: T YOU fire (seen by anim, not by graphic) at tick {} target={} dist={}", now, tag((NPC) tgt), distTo((NPC) tgt));
	}

	/**
	 * One line per tick (file only) while armed and a set mob is around, so a short fatal log can be replayed exactly:
	 * the overhead that's up, your tile, your Ayak timing, the first mob's cadence, what switching wants next, every
	 * set mob's target / distance / last attack, and the GO status the overlay is showing for each second-mob candidate.
	 */
	private void logState(int now)
	{
		StringBuilder mobs = new StringBuilder();
		int count = 0;
		for (NPC n : client.getNpcs())
		{
			if (n == null || kindOf(n) == K_NONE) continue;
			Track t = tracks.get(n.getIndex());
			if (count++ > 0) mobs.append(", ");
			mobs.append(tag(n)).append(n.isDead() ? " DEAD" : "").append(" tgt=").append(who(n.getInteracting()))
				.append(" d=").append(distTo(n)).append(" lastAtk=").append(t != null && t.npc == n ? t.lastAttackTick : -1);
		}
		if (count == 0 && primary == null && hold == null) return;
		Player me = client.getLocalPlayer();
		StringBuilder sb = new StringBuilder(256);
		sb.append("prayerHelpJ: T STATE tick ").append(now)
			.append(" up=").append(nameOf(activeOverhead()))
			.append(" pray=").append(client.getBoostedSkillLevel(Skill.PRAYER))
			.append(" hp=").append(client.getBoostedSkillLevel(Skill.HITPOINTS))
			.append(" you=").append(me == null ? "?" : regionTile(me.getWorldLocation()))
			.append(" ayakLastFire=").append(lastMyFireTick)
			.append(" fireIfClickNow=").append(fireTickFor(now));
		if (primary != null && awaitingFirst)
		{
			sb.append(" | first=").append(tag(primary)).append(" HOLDING ").append(nameOf(primaryStyle))
				.append(" since lock-on ").append(lockOnTick).append(" (timer rule predicts first attack ").append(firstExpectTick).append(")");
			if (deathSeenTick >= 0) sb.append(" deathGraceFrom=").append(deathSeenTick);
		}
		else if (primary != null)
		{
			boolean attackNext = Math.floorMod(now + 1 - anchor, ATTACK_PERIOD) == 0;
			int nextAtk = anchor;
			while (nextAtk < now) nextAtk += ATTACK_PERIOD;
			sb.append(" | first=").append(tag(primary)).append(" pray=").append(nameOf(primaryStyle))
				.append(" anchor=").append(anchor).append(" nextFirstAtk=").append(nextAtk)
				.append(" wantNextTick=").append(nameOf(attackNext ? primaryStyle : otherStyle));
			if (deathSeenTick >= 0) sb.append(" deathGraceFrom=").append(deathSeenTick);
			for (NPC n : secondCandidates())
			{
				String[] st = secondStatus(n);
				sb.append(" | 2nd=").append(tag(n)).append(" d=").append(distTo(n)).append(' ')
					.append("wait".equals(st[1]) ? "(no GO shown)" : st[0]);
			}
		}
		else if (hold != null)
		{
			sb.append(" | HOLD ").append(nameOf(hold)).append(" for ").append(kindName(holdKind));
		}
		else
		{
			sb.append(" | switching off");
		}
		sb.append(" | mobs: ").append(count == 0 ? "none" : mobs.toString());
		// Everything targeting you (hitsplats don't say who hit you), plus Zuk and the glyph for context.
		StringBuilder onMe = new StringBuilder();
		String zuk = "", glyph = "";
		for (NPC n : client.getNpcs())
		{
			if (n == null) continue;
			if (me != null && n.getInteracting() == me)
			{
				if (onMe.length() > 0) onMe.append(", ");
				onMe.append(tag(n)).append(" anim=").append(n.getAnimation()).append(" d=").append(distTo(n));
			}
			String nm = n.getName();
			if (nm == null) continue;
			if (nm.equalsIgnoreCase("TzKal-Zuk")) zuk = " zuk hp=" + n.getHealthRatio() + "/" + n.getHealthScale() + " anim=" + n.getAnimation();
			else if (nm.equalsIgnoreCase("Ancestral Glyph"))
				glyph = " glyph at " + regionTile(n.getWorldLocation()) + " hp=" + n.getHealthRatio() + "/" + n.getHealthScale();
		}
		sb.append(" | onMe: ").append(onMe.length() == 0 ? "none" : onMe.toString()).append(zuk).append(glyph);
		if (!pending.isEmpty()) sb.append(" | jadPending=").append(pending);
		fileOnly(sb.toString());
	}

	/** CLICKCHECK: a plugin prayer click should be active the next tick; report it, or LATE (+2) / NEVER. */
	private void verifyClicks(int now)
	{
		for (Iterator<ClickCheck> it = clickChecks.iterator(); it.hasNext(); )
		{
			ClickCheck c = it.next();
			if (now <= c.tick) continue;
			boolean on = client.isPrayerActive(c.prayer);
			if (now == c.tick + 1)
			{
				if (on) { fileOnly("prayerHelpJ: T CLICKCHECK " + nameOf(c.prayer) + " clicked at " + c.tick + " -> active at " + now + ": YES"); it.remove(); }
				else c.missedOnce = true;
			}
			else
			{
				fileOnly("prayerHelpJ: T CLICKCHECK " + nameOf(c.prayer) + " clicked at " + c.tick + " -> "
					+ (on ? "LATE (active only at " + now + ")" : "NOT active at " + (c.tick + 1) + " or " + now + " (dropped, or switched away)"));
				it.remove();
			}
		}
	}

	/** Logs protection-prayer menu clicks and whether they came from the plugin or from YOU. */
	private void logPrayerMenuClick(MenuOptionClicked e)
	{
		String opt = e.getMenuOption();
		if (opt == null || !(opt.startsWith("Activate") || opt.startsWith("Deactivate"))) return;
		int w = e.getParam1();
		for (Prayer p : new Prayer[] { Prayer.PROTECT_FROM_MAGIC, Prayer.PROTECT_FROM_MISSILES, Prayer.PROTECT_FROM_MELEE })
		{
			if (Prayers.widgetId(client, p) != w) continue;
			int now = client.getTickCount();
			Integer pt = pluginPrayerClicks.get(w);
			boolean byPlugin = pt != null && now - pt <= 1;
			fileOnly("prayerHelpJ: T PRAYERCLICK " + opt + " " + nameOf(p) + " by " + (byPlugin ? "plugin" : "YOU (manual)") + " at tick " + now);
			return;
		}
	}

	private void logZukAnim(AnimationChanged event)
	{
		Actor a = event.getActor();
		if (!(a instanceof NPC)) return;
		String nm = ((NPC) a).getName();
		if (nm == null || !nm.equalsIgnoreCase("TzKal-Zuk")) return;
		int anim = a.getAnimation();
		if (anim != -1) fileOnly("prayerHelpJ: T ZUK anim " + anim + " at tick " + client.getTickCount());
	}

	/** Errors inside the plugin's handlers: logged with a stack trace (client log + file) instead of failing silently. */
	private void reportError(String where, Throwable t)
	{
		out("prayerHelpJ: ERROR in {} at tick {}: {}", where, client.getTickCount(), String.valueOf(t));
		StackTraceElement[] st = t.getStackTrace();
		for (int i = 0; i < Math.min(st.length, 15); i++) fileOnly("prayerHelpJ:     at " + st[i]);
	}

	/**
	 * Lock-on: the first set mob to lock on to you is the first mob. Its prayer goes up now (active next tick) and is HELD
	 * until its first attack on you is actually seen -- that attack can be lock-on + 2, + 3 or later depending on where
	 * the mob's own timer is (Zuk logs 1429 / 3524) -- then switching starts from that attack.
	 */
	private void startOnLockOn(NPC npc)
	{
		if (!flicking || primary != null) return;
		int k = kindOf(npc);
		if (k == K_NONE || !pairAlive(k)) return;
		int now = client.getTickCount();
		int predicted = timerPredictFirst(npc, now);   // log only
		setPrimary(npc, k, -1, predicted, "locked on to you");
		awaitingFirst = true;
		lockOnTick = now;
		out("prayerHelpJ: SET holding {} from tick {} (active {}) until {}'s first attack on you is seen; timer rule predicts tick {}{} (log only)",
			nameOf(primaryStyle), now, now + 1, tag(npc), predicted < 0 ? "?" : String.valueOf(predicted),
			predicted < 0 ? "" : " = lock-on + " + (predicted - now));
		drive(now);
	}

	private void setPrimary(NPC npc, int kind, int anchorTick, int expectFirst, String why)
	{
		primary = npc;
		primaryKind = kind;
		otherKind = partnerOf(kind);
		primaryStyle = styleOfKind(kind);
		otherStyle = styleOfKind(otherKind);
		hold = null;
		holdKind = K_NONE;
		anchor = anchorTick;
		firstExpectTick = expectFirst;
		firstChecked = false;
		awaitingFirst = false;
		lockOnTick = -1;
		out("prayerHelpJ: SET first mob = {} at tick {} ({}): {} on its attack ticks, {} in between",
			tag(npc), client.getTickCount(), why, nameOf(primaryStyle), nameOf(otherStyle));
	}

	private void clearPrimary(String why)
	{
		out("prayerHelpJ: SET switching stopped at tick {} -- {}", client.getTickCount(), why);
		primary = null;
		primaryKind = K_NONE;
		otherKind = K_NONE;
		primaryStyle = null;
		otherStyle = null;
		anchor = -1;
		deathSeenTick = -1;
		firstExpectTick = -1;
		awaitingFirst = false;
		lockOnTick = -1;
	}

	// ---- Set kinds: the Zuk pair, Jal-Xil (Protect from Missiles) and Jal-Zek (Protect from Magic) ----
	private static final int K_NONE = 0, K_XIL = 1, K_ZEK = 2, K_COUNT = 3;

	private int kindOf(NPC n)
	{
		if (n == null) return K_NONE;
		Prayer f = fixedStyleOf(n);
		if (f == Prayer.PROTECT_FROM_MISSILES) return K_XIL;
		if (f == Prayer.PROTECT_FROM_MAGIC) return K_ZEK;
		return K_NONE;
	}

	private static int partnerOf(int k)
	{
		switch (k)
		{
			case K_XIL: return K_ZEK;
			case K_ZEK: return K_XIL;
			default: return K_NONE;
		}
	}

	private static Prayer styleOfKind(int k)
	{
		switch (k)
		{
			case K_XIL: return Prayer.PROTECT_FROM_MISSILES;
			case K_ZEK: return Prayer.PROTECT_FROM_MAGIC;
			default: return null;
		}
	}

	private static String kindName(int k)
	{
		switch (k)
		{
			case K_XIL: return "Xil";
			case K_ZEK: return "Zek";
			default: return "none";
		}
	}

	private static boolean isSetAttackAnim(int k, int anim)
	{
		switch (k)
		{
			case K_XIL: return anim == XIL_RANGE_ANIM;
			case K_ZEK: return anim == ZEK_MAGE_ANIM;
			default: return false;
		}
	}

	/** True while at least one live (not dying) mob of this kind AND of its partner kind are in the scene. */
	private boolean pairAlive(int k)
	{
		int p = partnerOf(k);
		boolean a = false, b = false;
		for (NPC n : client.getNpcs())
		{
			if (n == null || n.isDead()) continue;
			int kk = kindOf(n);
			if (kk == k) a = true;
			else if (kk == p) b = true;
		}
		return a && b;
	}

	private Prayer activeOverhead()
	{
		if (client.isPrayerActive(Prayer.PROTECT_FROM_MAGIC)) return Prayer.PROTECT_FROM_MAGIC;
		if (client.isPrayerActive(Prayer.PROTECT_FROM_MISSILES)) return Prayer.PROTECT_FROM_MISSILES;
		if (client.isPrayerActive(Prayer.PROTECT_FROM_MELEE)) return Prayer.PROTECT_FROM_MELEE;
		return null;
	}

	private static String nameOf(Prayer p)
	{
		if (p == Prayer.PROTECT_FROM_MAGIC) return "mage";
		if (p == Prayer.PROTECT_FROM_MISSILES) return "range";
		if (p == Prayer.PROTECT_FROM_MELEE) return "melee";
		return "none";
	}

	/** Overlay text: which mob the set switching is following, or "-" when not switching. */
	String setStatus()
	{
		return primary == null ? "-" : kindName(primaryKind) + " first" + (awaitingFirst ? " (holding)" : "");
	}

	// --- Always-on timing logger for Xil/Zek (no F8 needed): logs each attack-animation START tick and each
	//     projectile LAUNCH tick, so L = projectileTick - animTick. Jad is deliberately not logged here. ---

	private void logXilZekAnim(AnimationChanged event)
	{
		Actor actor = event.getActor();
		if (!(actor instanceof NPC)) return;
		NPC npc = (NPC) actor;
		int anim;
		try { anim = npc.getAnimation(); } catch (Throwable t) { return; }
		if (anim != XIL_RANGE_ANIM && anim != ZEK_MAGE_ANIM) return;
		// Also print WHO played it and WHO it is aimed at, so a log shows which gate (id/name or target) drops it.
		int id;
		try { id = npc.getId(); } catch (Throwable t) { id = -1; }
		Actor tgt = npc.getInteracting();
		Actor me = client.getLocalPlayer();
		String tgtDesc = tgt == null ? "null" : (tgt == me ? "ME" : String.valueOf(tgt.getName()));
		Prayer style = fixedStyleOf(npc);
		out("prayerHelpJ: {} attack anim {} at tick {} [id={} name={} target={} style={}]",
			anim == XIL_RANGE_ANIM ? "XIL" : "ZEK", anim, client.getTickCount(),
			id, npc.getName(), tgtDesc, style == null ? "NOT-RECOGNIZED" : style);
	}

	@Subscribe
	public void onProjectileMoved(ProjectileMoved event)
	{
		try { onProjectileMovedImpl(event); }
		catch (Throwable t) { reportError("onProjectileMoved", t); }
	}

	private void onProjectileMovedImpl(ProjectileMoved event)
	{
		Projectile pr = event.getProjectile();
		if (pr == null) return;
		int id;
		try { id = pr.getId(); } catch (Throwable t) { return; }
		if (id != XIL_RANGE_PROJECTILE && id != ZEK_MAGE_PROJECTILE) return;
		if (seenProjectiles.size() > 512) seenProjectiles.clear();   // cap growth over a long session
		if (!seenProjectiles.add(pr)) return;                        // first sight = launch tick; print once
		out("prayerHelpJ: {} projectile {} launched at tick {}", id == ZEK_MAGE_PROJECTILE ? "ZEK" : "XIL", id, client.getTickCount());
	}

	/** True if this NPC is a Jad -- by id {7700,7704,10623} or name "JalTok-Jad". */
	private boolean isJad(NPC npc)
	{
		int id;
		try { id = npc.getId(); } catch (Throwable t) { id = -1; }
		for (int j : JAD_IDS) if (id == j) return true;
		String name = npc.getName();
		return name != null && name.equalsIgnoreCase(JAD_NAME);
	}

	/** True if this NPC is currently targeting the local player, so its attack is aimed at us. */
	private boolean targetingMe(NPC npc)
	{
		if (npc == null) return false;
		Actor me = client.getLocalPlayer();
		return me != null && npc.getInteracting() == me;
	}

	/** The protection prayer a Jad attack animation calls for, or null if the animation is not a magic/ranged attack. */
	private static Prayer jadPrayerForAnim(int anim)
	{
		for (int a : MAGE_ANIMS)  if (anim == a) return Prayer.PROTECT_FROM_MAGIC;
		for (int a : RANGE_ANIMS) if (anim == a) return Prayer.PROTECT_FROM_MISSILES;
		return null;
	}

	/** Jal-Xil -> Missiles, Jal-Zek -> Magic (by id or name, case-insensitive); null if neither. Style is fixed. */
	private Prayer fixedStyleOf(NPC npc)
	{
		int id;
		try { id = npc.getId(); } catch (Throwable t) { id = -1; }
		String name = npc.getName();
		for (int x : XIL_IDS) if (id == x) return Prayer.PROTECT_FROM_MISSILES;
		if (name != null && name.equalsIgnoreCase(XIL_NAME)) return Prayer.PROTECT_FROM_MISSILES;
		for (int z : ZEK_IDS) if (id == z) return Prayer.PROTECT_FROM_MAGIC;
		if (name != null && name.equalsIgnoreCase(ZEK_NAME)) return Prayer.PROTECT_FROM_MAGIC;
		return null;
	}

	/** True when this animation is the mob's attack (the cadence anchor): 7605 for Jal-Xil, 7610 for Jal-Zek. */
	private static boolean isAttackAnim(Prayer style, int anim)
	{
		if (style == Prayer.PROTECT_FROM_MISSILES) return anim == XIL_RANGE_ANIM;
		if (style == Prayer.PROTECT_FROM_MAGIC)    return anim == ZEK_MAGE_ANIM;
		return false;
	}

	/** Activate the given overhead if it isn't already up (OSRS auto-swaps the previous overhead off); the prayer is left on -- a later style swaps it, nothing turns it off. */
	private boolean wantPrayer(Prayer p)
	{
		if (p == null || client.isPrayerActive(p)) return false;   // already up -> leave it on
		int widget = Prayers.widgetId(client, p);
		if (widget < 0) return false;
		router.activatePrayer(widget, Prayers.name(p));
		int now = client.getTickCount();
		pluginPrayerClicks.put(widget, now);          // so the click can be told apart from a manual one
		clickChecks.add(new ClickCheck(p, now));      // verified next tick (CLICKCHECK line)
		return true;   // click sent
	}

	/** Number of Jads currently in the scene -- shown on the overlay. */
	int jadCount()
	{
		int n = 0;
		for (NPC npc : client.getNpcs())
		{
			if (npc == null) continue;
			if (isJad(npc)) n++;
		}
		return n;
	}

	@Override public void keyTyped(KeyEvent e) {}
	@Override public void keyReleased(KeyEvent e) {}

	@Override
	public void keyPressed(KeyEvent e)
	{
		if (!config.toggleKey().matches(e)) return;
		flicking = !flicking;
		out("prayerHelpJ: {} at tick {}", flicking ? "ARMED (F8)" : "DISARMED (F8)", client.getTickCount());
		e.consume();
	}

	// ===================== Tag-timing test logging (always on, no F8) =====================
	// Records what is needed to learn when a 4-tick mob first attacks you after you tag it: your attack click and
	// attack (weapon, tiles, distance), every hitsplat / graphic on the mob, its animations and target changes.
	// Tracks Jal-Xil / Jal-Zek by NPC index. All lines start "prayerHelpJ: T ". The PRAY / CHECK / INFO lines are the
	// scorecard for the Zuk runs (INFO settles how a mob leaving the glyph times its first attack).

	private static final int SECOND_RADIUS = 12;              // second-mob candidates within this many tiles are judged
	private static final int AYAK_MAX_RANGE = 8;              // Eye of Ayak attack range; beyond it you'd walk before firing

	// Your weapon (measured): Eye of Ayak, 3-tick, attack anim 12397; graphic 3368 (hit) / 85 (splash) appears on the
	// target on the tick the attack fires.
	private static final int AYAK_ID = 31113;
	private static final int AYAK_SPEED = 3;
	private static final int AYAK_ANIM = 12397;
	private static final int AYAK_FIRE_GFX_HIT = 3368;
	private static final int AYAK_FIRE_GFX_SPLASH = 85;
	private static final int FIRST_ATTACK_AFTER_LOCK = 2;     // the earliest a mob attacks you after locking on (lock-on + 2)

	// Timer rule (Zuk logs 1429 / 3524; LOGGED ONLY, nothing prays from it yet): a set mob keeps its own 4-tick timer,
	// started at its spawn (first glyph attack spawn + 6 for a Zek, spawn + 8 for a Xil); its first attack on you is its
	// next timer tick at or after lock-on, but never sooner than lock-on + 2.
	private static final int ZEK_FIRST_AFTER_SPAWN = 6;
	private static final int XIL_FIRST_AFTER_SPAWN = 8;
	private static final int SHADOW_ID = 27275;   // Tumeken's shadow
	private static final int KODAI_ID = 21006;    // Kodai wand

	/** The mob's next timer tick at or after t (from its last attack, else its spawn); -1 if unknown. */
	private int timerTickAtOrAfter(NPC npc, int t)
	{
		Track tr = tracks.get(npc.getIndex());
		if (tr == null || tr.npc != npc) return -1;
		int k = kindOf(npc);
		int base;
		if (tr.lastAttackTick >= 0) base = tr.lastAttackTick;
		else if (tr.spawnTick >= 0 && k == K_ZEK) base = tr.spawnTick + ZEK_FIRST_AFTER_SPAWN;
		else if (tr.spawnTick >= 0 && k == K_XIL) base = tr.spawnTick + XIL_FIRST_AFTER_SPAWN;
		else return -1;
		int c = base;
		while (c < t) c += ATTACK_PERIOD;
		return c;
	}

	/** Timer rule: first attack on you after locking on at lockTick; -1 if its timer is unknown. */
	private int timerPredictFirst(NPC npc, int lockTick)
	{
		int c = timerTickAtOrAfter(npc, lockTick);
		return c < 0 ? -1 : Math.max(c, lockTick + FIRST_ATTACK_AFTER_LOCK);
	}

	/** Hit delay on an NPC for the weapon you hold (wiki formulas + the 1 tick NPCs add); -1 if unknown. Kodai unverified. */
	private static int weaponHitDelay(int weapon, int d)
	{
		if (d < 1) return -1;
		if (weapon == AYAK_ID) return ayakHitDelay(d);
		if (weapon == SHADOW_ID) return 2 + (1 + d) / 3 + 1;   // matches 3524 log (d4 -> 4, d6 -> 5)
		if (weapon == KODAI_ID) return 1 + (1 + d) / 3 + 1;
		return -1;
	}

	private static String weaponName(int w)
	{
		return w == AYAK_ID ? "Ayak" : w == SHADOW_ID ? "Shadow" : w == KODAI_ID ? "Kodai" : "weapon " + w;
	}

	/** One tracked mob: its attack animation (preset or learned) and last attack tick. */
	static final class Track
	{
		final NPC npc;
		int attackAnim;
		int lastAttackTick = -1;
		int spawnTick = -1;
		final Map<Integer, Integer> lastAnimTick = new HashMap<>();
		Track(NPC npc, int attackAnim) { this.npc = npc; this.attackAnim = attackAnim; }
	}

	/** A logged go / no-go prediction for one second-mob tag, checked against its lock-on and first attack. */
	private static final class Pred
	{
		final NPC npc;
		final int clickTick, fireTick, hitTick, resetTick, laterTick;
		final boolean go;
		int actualFire = -1;    // first fire tick seen after the click
		int lockTick = -1;
		boolean checked;        // lock-on checked
		boolean attackLogged;   // its first real attack logged
		int timerFromLock = -1; // timer rule's first attack, from the actual lock-on (log only)
		Pred(NPC npc, int clickTick, int fireTick, int hitTick, int resetTick, int laterTick, boolean go)
		{
			this.npc = npc; this.clickTick = clickTick; this.fireTick = fireTick; this.hitTick = hitTick;
			this.resetTick = resetTick; this.laterTick = laterTick; this.go = go;
		}
	}

	private final Map<Integer, Track> tracks = new HashMap<>();
	private final Map<Integer, Pred> preds = new HashMap<>();
	private int lastYouAnimTick = -1;
	private int lastMyFireTick = -100;
	private Actor lastMyFireTarget = null;   // what your last detected attack was aimed at

	// LOCKCHECK (log only): your last attack on each set mob, any weapon, from the graphic that lands on it the tick it
	// fires -- to settle whether a SPLASH locks a mob on at a different tick than a HIT (1429 log: splash -> fire + 1).
	private static final class FireSeen
	{
		final NPC npc; final int tick, gfx, weapon, dist;
		FireSeen(NPC npc, int tick, int gfx, int weapon, int dist) { this.npc = npc; this.tick = tick; this.gfx = gfx; this.weapon = weapon; this.dist = dist; }
	}
	private final Map<Integer, FireSeen> lastFireOn = new HashMap<>();
	private static final int SHADOW_FIRE_GFX = 2127;
	private static final int KODAI_FIRE_GFX = 377;

	private static String fireKind(int gfx)
	{
		if (gfx == AYAK_FIRE_GFX_SPLASH) return "SPLASH";
		if (gfx == AYAK_FIRE_GFX_HIT || gfx == SHADOW_FIRE_GFX) return "HIT";
		if (gfx == KODAI_FIRE_GFX) return "HIT?";
		return "?";
	}

	/** One line when a set mob locks on to you: your last attack on it (hit / splash), and which lock-on rule matched. */
	private void logLockCheck(NPC npc, int now)
	{
		FireSeen f = lastFireOn.get(npc.getIndex());
		if (f == null || f.npc != npc || now - f.tick > 12)
		{
			out("prayerHelpJ: T LOCKCHECK {} locked on at tick {}: no attack of yours on it seen in the last 12 ticks", tag(npc), now);
			return;
		}
		int hd = weaponHitDelay(f.weapon, f.dist);
		int hitLock = hd > 0 ? f.tick + hd : -1, splashLock = f.tick + 1;
		String match = now == hitLock ? "matches HIT timing (fire + hit delay)"
			: now == splashLock ? "matches SPLASH timing (fire + 1)" : "matches neither";
		out("prayerHelpJ: T LOCKCHECK {} locked on at tick {}: your {} attack ({}, graphic {}, d={}) fired {} -> lock-on = fire + {}; hit timing {} / splash timing {} -> {}",
			tag(npc), now, weaponName(f.weapon), fireKind(f.gfx), f.gfx, f.dist, f.tick, now - f.tick,
			hitLock < 0 ? "?" : String.valueOf(hitLock), splashLock, match);
	}
	private int lastPolledAnim = -1, lastPolledFrame = -1;   // your animation last tick, to spot a restarted attack anim

	/** Writes a line to the client log AND to Prayer Help J's own file ("{}" placeholders, slf4j style). */
	private void out(String fmt, Object... args)
	{
		String msg = MessageFormatter.arrayFormat(fmt, args).getMessage();
		log.info(msg);
		PrayerHelpJFileLog f = fileLog;
		if (f != null) f.add(msg);
	}

	/** Writes a line to Prayer Help J's own file only (the per-tick STATE lines), keeping the client log readable. */
	private void fileOnly(String msg)
	{
		PrayerHelpJFileLog f = fileLog;
		if (f != null) f.add(msg);
	}

	/** For the test overlay. */
	Collection<Track> testTracks() { return tracks.values(); }
	int tick() { return client.getTickCount(); }

	/** Logged / tracked mobs: Jal-Xil and Jal-Zek. */
	private boolean isLogged(NPC npc)
	{
		return npc != null && fixedStyleOf(npc) != null;
	}

	private Track track(NPC npc)
	{
		Track t = tracks.get(npc.getIndex());
		if (t == null || t.npc != npc)   // a respawn can reuse an index
		{
			Prayer st = fixedStyleOf(npc);
			int atk = st == Prayer.PROTECT_FROM_MISSILES ? XIL_RANGE_ANIM : (st == Prayer.PROTECT_FROM_MAGIC ? ZEK_MAGE_ANIM : -1);
			t = new Track(npc, atk);
			tracks.put(npc.getIndex(), t);
		}
		return t;
	}

	private boolean isAttackFor(NPC npc, Track t, int anim)
	{
		int k = kindOf(npc);
		return k != K_NONE ? isSetAttackAnim(k, anim) : anim == t.attackAnim;
	}

	private static String tag(NPC npc)
	{
		return (npc.getName() == null ? "npc" : npc.getName()) + "#" + npc.getIndex();
	}

	private String who(Actor a)
	{
		if (a == null) return "none";
		if (a == client.getLocalPlayer()) return "ME";
		if (a instanceof NPC) return tag((NPC) a);
		return "OTHER-PLAYER";
	}

	private int sizeOf(NPC npc)
	{
		try
		{
			NPCComposition c = npc.getTransformedComposition();
			if (c == null) c = npc.getComposition();
			return c == null ? 1 : Math.max(1, c.getSize());
		}
		catch (Throwable t) { return 1; }
	}

	/** {dx, dy}: edge-to-edge tile gaps from your tile to the NPC's footprint (SW tile + size); null if unknown. */
	private int[] gaps(NPC npc)
	{
		Player me = client.getLocalPlayer();
		if (me == null || npc == null) return null;
		WorldPoint p = me.getWorldLocation(), sw = npc.getWorldLocation();
		if (p == null || sw == null) return null;
		int s = sizeOf(npc);
		int dx = p.getX() < sw.getX() ? sw.getX() - p.getX() : Math.max(0, p.getX() - (sw.getX() + s - 1));
		int dy = p.getY() < sw.getY() ? sw.getY() - p.getY() : Math.max(0, p.getY() - (sw.getY() + s - 1));
		return new int[] { dx, dy };
	}

	/** Edge-to-edge tile distance (Chebyshev); -1 if unknown. */
	private int distTo(NPC npc)
	{
		int[] g = gaps(npc);
		return g == null ? -1 : Math.max(g[0], g[1]);
	}

	/** Melee reach: directly next to the footprint, not diagonal. */
	private boolean meleeAdjacent(NPC npc)
	{
		int[] g = gaps(npc);
		return g != null && ((g[0] == 1 && g[1] == 0) || (g[0] == 0 && g[1] == 1));
	}

	/** Region-local "x,y" (template coords inside instances such as the Inferno), to compare with the spawn map. */
	private String regionTile(WorldPoint wp)
	{
		Player me = client.getLocalPlayer();
		if (wp == null || me == null) return "?";
		try
		{
			WorldPoint meT = WorldPoint.fromLocalInstance(client, me.getLocalLocation());
			WorldPoint meW = me.getWorldLocation();
			return (meT.getRegionX() + (wp.getX() - meW.getX())) + "," + (meT.getRegionY() + (wp.getY() - meW.getY()));
		}
		catch (Throwable t) { return wp.getRegionX() + "," + wp.getRegionY(); }
	}

	private int weaponId()
	{
		ItemContainer eq = client.getItemContainer(InventoryID.EQUIPMENT);
		if (eq == null) return -1;
		Item it = eq.getItem(EquipmentInventorySlot.WEAPON.getSlotIdx());
		return it == null ? -1 : it.getId();
	}

	// ---------------- Go / no-go for tagging the SECOND mob (the other set mob, still on the glyph) ----------------

	/** Eye of Ayak hit delay on an NPC (wiki table + the 1 tick NPCs add); -1 when unknown. */
	private static int ayakHitDelay(int d)
	{
		if (d < 1) return -1;
		if (d <= 2) return 2;
		if (d <= 8) return 3;
		return 1 + (3 + d) / 6 + 1;   // past the table: the bow formula it matches
	}

	/** Tick your attack fires if you click on clickTick: then if the Ayak is ready, else its next ready tick. */
	private int fireTickFor(int clickTick)
	{
		int ready = lastMyFireTick + AYAK_SPEED;
		// Rhythm fallback: still auto-attacking the same target, but an attack that was due before the click wasn't
		// detected -> assume the 3-tick rhythm continued (the latest rhythm attack at or before the click), so the
		// weapon is NOT taken as ready when it may not be. Once you stop (target changed / cleared), plain "last + 3".
		Player me = client.getLocalPlayer();
		Actor tgt = me == null ? null : me.getInteracting();
		if (ready < clickTick && tgt != null && tgt == lastMyFireTarget && clickTick - lastMyFireTick <= 3 * AYAK_SPEED
			&& weaponId() == AYAK_ID)
		{
			int assumedLast = lastMyFireTick + ((clickTick - lastMyFireTick) / AYAK_SPEED) * AYAK_SPEED;
			ready = assumedLast + AYAK_SPEED;
		}
		return Math.max(clickTick, ready);
	}

	private static boolean offTick(int attackTick, int firstMobAttackTick)
	{
		return Math.floorMod(attackTick - firstMobAttackTick, ATTACK_PERIOD) != 0;
	}

	/**
	 * Predicted first-attack ticks of this second mob if you click on clickTick: {reset rule, later-of rule or -1}.
	 * Reset (measured): first attack = your hit (its lock-on) + 2. Zuk only, unconfirmed: a mob mid-cycle on the glyph
	 * might instead wait for its next cycle tick if that is later -- both are checked until a Zuk log settles it.
	 */
	private int[] predictSecond(NPC npc, int clickTick)
	{
		int hd = ayakHitDelay(distTo(npc));
		if (hd < 0) return null;
		int hit = fireTickFor(clickTick) + hd;
		int reset = hit + FIRST_ATTACK_AFTER_LOCK;
		int later = -1;
		int k = kindOf(npc);
		if (k == K_XIL || k == K_ZEK)
		{
			Track t = tracks.get(npc.getIndex());
			int now = client.getTickCount();
			if (t != null && t.npc == npc && t.lastAttackTick >= 0 && now - t.lastAttackTick <= 8)
			{
				// Its first glyph-cycle tick AT or after your hit (a strictly-after version is ruled out by the 2507 and
				// 12907 Zuk logs: it can't produce the first attacks seen there; at-or-after fits all four Zuk logs).
				int c = t.lastAttackTick;
				while (c < hit) c += ATTACK_PERIOD;
				later = Math.max(reset, c);
			}
		}
		return new int[] { reset, later };
	}

	/**
	 * GO for a click on clickTick only if BOTH possible fire ticks (click -> fire measured at 0 or 1 tick) and every
	 * candidate rule put the second mob's attacks OFF the first mob's attack ticks (anchor, anchor+4, ...).
	 */
	private boolean safeClick(NPC npc, int clickTick)
	{
		if (primary == null || awaitingFirst) return false;
		for (int c = clickTick; c <= clickTick + 1; c++)
		{
			int[] p = predictSecond(npc, c);
			if (p == null || !offTick(p[0], anchor)) return false;
			if (p[1] >= 0 && !offTick(p[1], anchor)) return false;
		}
		return true;
	}

	/** Second mobs to judge: the first mob's partner kind, alive, not yet on you, within SECOND_RADIUS. */
	List<NPC> secondCandidates()
	{
		List<NPC> out = new ArrayList<>();
		if (primary == null || otherKind == K_NONE) return out;
		Player me = client.getLocalPlayer();
		for (NPC n : client.getNpcs())
		{
			if (n == null || n.isDead() || kindOf(n) != otherKind || n.getInteracting() == me) continue;
			int d = distTo(n);
			if (d >= 0 && d <= SECOND_RADIUS) out.add(n);
		}
		return out;
	}

	/** {text, state}: "GO (X)" (X ticks left in this window) / "Go in (X)"; state "wait" = can't judge, show nothing. */
	String[] secondStatus(NPC npc)
	{
		if (primary == null || awaitingFirst) return new String[] { "", "wait" };   // holding: first mob's timing not known yet
		if (weaponId() != AYAK_ID) return new String[] { "", "wait" };             // GO is worked out for the Eye of Ayak only
		int d = distTo(npc);
		if (d < 1 || d > AYAK_MAX_RANGE) return new String[] { "", "wait" };
		int now = client.getTickCount();
		if (safeClick(npc, now))
		{
			int left = 1;
			while (left < 8 && safeClick(npc, now + left)) left++;
			return new String[] { "GO (" + left + ")", "go" };
		}
		for (int k = 1; k < 8; k++)
			if (safeClick(npc, now + k)) return new String[] { "Go in (" + k + ")", "nogo" };
		return new String[] { "Go in (8+)", "nogo" };
	}

	/** "n (STACKED|off-ticked)" offset of an attack tick from the first mob's attack ticks, "?" when unknown. */
	private String offStr(int attackTick)
	{
		if (attackTick < 0 || primary == null || awaitingFirst) return "?";
		int o = Math.floorMod(attackTick - anchor, ATTACK_PERIOD);
		return o + (o == 0 ? " STACKED" : " off-ticked");
	}

	/** Panel line for the nearest second-mob candidate, or null when none. */
	String[] secondPanel()
	{
		NPC best = null;
		int bd = Integer.MAX_VALUE;
		for (NPC n : secondCandidates()) { int d = distTo(n); if (d < bd) { bd = d; best = n; } }
		return best == null ? null : secondStatus(best);
	}

	// ---------------- Event handlers ----------------

	/** Your attack animations, the logged mobs' animations (learns attack anims), and a prayer check on every set-mob attack on you. */
	private void testTrackAnim(AnimationChanged event)
	{
		Actor a = event.getActor();
		if (a == null) return;
		int now = client.getTickCount();
		if (a == client.getLocalPlayer())
		{
			int anim = a.getAnimation();
			Actor tgt = a.getInteracting();
			if (anim == -1 || !(tgt instanceof NPC) || !isLogged((NPC) tgt)) return;
			NPC n = (NPC) tgt;
			out("prayerHelpJ: T YOU anim {} at tick {} weapon={} target={} dist={} you={} targetSW={} size={}",
				anim, now, weaponId(), tag(n), distTo(n), regionTile(a.getWorldLocation()), regionTile(n.getWorldLocation()), sizeOf(n));
			lastYouAnimTick = now;
			return;
		}
		if (!(a instanceof NPC)) return;
		NPC npc = (NPC) a;
		if (!isLogged(npc)) return;
		int anim = npc.getAnimation();
		if (anim == -1) return;
		Track t = track(npc);
		Integer prev = t.lastAnimTick.put(anim, now);
		if (t.attackAnim < 0 && prev != null && now - prev == ATTACK_PERIOD)
		{
			t.attackAnim = anim;
			out("prayerHelpJ: T learned attack anim {} for {} (repeated after 4 ticks)", anim, tag(npc));
		}
		if (isAttackFor(npc, t, anim)) t.lastAttackTick = now;
		if (!isAttackFor(npc, t, anim))   // attack anims already have their own XIL / ZEK line; log the others (death, melee, ...)
		{
			out("prayerHelpJ: T NPC {} anim {} at tick {} (since its last {}: {}) target={} dist={}", tag(npc), anim, now, anim,
				prev == null ? "-" : String.valueOf(now - prev), who(npc.getInteracting()), distTo(npc));
		}
		int kind = kindOf(npc);
		if (kind != K_NONE && isSetAttackAnim(kind, anim) && npc.getInteracting() == client.getLocalPlayer())
		{
			Prayer need = styleOfKind(kind), up = activeOverhead();
			out("prayerHelpJ: T PRAY {} attack at tick {}: overhead={} needed={} -> {}", tag(npc), now, nameOf(up), nameOf(need),
				up == need ? "OK" : "WRONG");
		}
		checkPrediction(npc, anim, now);
	}

	/** CHECK: a predicted second mob locked on to you. Compare with the predicted hit tick; its attacks start lock-on + 2. */
	private void checkLockOn(NPC npc, int now)
	{
		Pred p = preds.get(npc.getIndex());
		if (p == null || p.checked || p.npc != npc) return;
		p.checked = true;
		p.lockTick = now;
		int zukFirst = now + FIRST_ATTACK_AFTER_LOCK;
		p.timerFromLock = timerPredictFirst(npc, now);
		String off = primary == null || awaitingFirst ? "?" : String.valueOf(Math.floorMod(zukFirst - anchor, ATTACK_PERIOD));
		String toff = primary == null || awaitingFirst || p.timerFromLock < 0 ? "?" : String.valueOf(Math.floorMod(p.timerFromLock - anchor, ATTACK_PERIOD));
		out("prayerHelpJ: T CHECK2 {} locked on at tick {}: timer rule predicts its first attack at {} -> offset from first mob's attack = {} ({}) (log only)",
			tag(npc), now, p.timerFromLock < 0 ? "?" : String.valueOf(p.timerFromLock), toff,
			"?".equals(toff) ? "?" : ("0".equals(toff) ? "STACKED" : "off-ticked"));
		out("prayerHelpJ: T CHECK {} locked on at tick {}: predicted {} (if fired on click) -> {}; fire was click + {}; its attacks start {} -> offset from first mob's attack = {} ({}); indicator showed {}",
			tag(npc), now, p.hitTick, now == p.hitTick ? "MATCH" : "MISS by " + (now - p.hitTick),
			p.actualFire < 0 ? "?" : String.valueOf(p.actualFire - p.clickTick), zukFirst, off,
			"0".equals(off) ? "STACKED" : "off-ticked", p.go ? "GO" : "NO-GO");
	}

	/** INFO: the predicted second mob's first real attack, against both rules -- settles how a mob leaving the glyph times it. */
	private void checkPrediction(NPC npc, int anim, int now)
	{
		Pred p = preds.get(npc.getIndex());
		if (p == null || p.attackLogged || p.npc != npc || p.lockTick < 0) return;
		int k = kindOf(npc);
		if (k == K_NONE || !isSetAttackAnim(k, anim) || npc.getInteracting() != client.getLocalPlayer()) return;
		p.attackLogged = true;
		int resetT = p.lockTick + FIRST_ATTACK_AFTER_LOCK;
		String verdict;
		if (now == resetT) verdict = "matches reset rule (lock-on + 2)";
		else if (p.laterTick >= 0 && now == p.laterTick) verdict = "matches later-of rule (waited for its glyph cycle)";
		else verdict = "matches neither rule";
		String off = primary == null || awaitingFirst ? "?" : String.valueOf(Math.floorMod(now - anchor, ATTACK_PERIOD));
		out("prayerHelpJ: T INFO {} first real attack at tick {} = lock-on + {}: {}; timer rule predicted {} -> {}; offset from first mob's attack = {} ({})",
			tag(npc), now, now - p.lockTick, verdict, p.timerFromLock < 0 ? "?" : String.valueOf(p.timerFromLock),
			p.timerFromLock < 0 ? "n/a" : (now == p.timerFromLock ? "MATCH" : "MISS by " + (now - p.timerFromLock)),
			off, "0".equals(off) ? "STACKED" : "off-ticked");
	}

	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked e)
	{
		try { onMenuOptionClickedImpl(e); }
		catch (Throwable t) { reportError("onMenuOptionClicked", t); }
	}

	private void onMenuOptionClickedImpl(MenuOptionClicked e)
	{
		logPrayerMenuClick(e);
		MenuEntry me = e.getMenuEntry();
		NPC npc = me == null ? null : me.getNpc();
		if (npc == null || !isLogged(npc)) return;
		int now = client.getTickCount();
		out("prayerHelpJ: T CLICK {} {} at tick {} dist={}", e.getMenuOption(), tag(npc), now, distTo(npc));
		if (primary == null || kindOf(npc) != otherKind || !"Attack".equalsIgnoreCase(e.getMenuOption())) return;
		if (npc.getInteracting() == client.getLocalPlayer()) return;   // already on you: a re-click, not a fresh tag
		Pred old = preds.get(npc.getIndex());
		if (old != null && old.npc == npc && !old.checked) return;     // already predicted this tag; ignore re-clicks
		int fire = fireTickFor(now), dNow = distTo(npc), hd = ayakHitDelay(dNow);
		int[] pr = predictSecond(npc, now);
		boolean ayak = weaponId() == AYAK_ID;
		boolean go = ayak && dNow >= 1 && dNow <= AYAK_MAX_RANGE && safeClick(npc, now);
		Pred p = new Pred(npc, now, fire, fire + Math.max(hd, 0), pr == null ? -1 : pr[0], pr == null ? -1 : pr[1], go);
		preds.put(npc.getIndex(), p);
		out("prayerHelpJ: T PREDICT tag {} clicked at tick {} dist={} showing {}: fire {} hit/lock-on {} attacks from {} (reset){}; first mob attack ticks {} + 4n -> offset {}",
			tag(npc), now, dNow, !ayak ? "nothing (not holding the Ayak)" : (go ? "GO" : "NO-GO"), fire, p.hitTick, p.resetTick,
			p.laterTick >= 0 ? " / " + p.laterTick + " (later-of)" : "", awaitingFirst ? "? (holding)" : String.valueOf(anchor),
			p.resetTick < 0 || awaitingFirst ? "?" : String.valueOf(Math.floorMod(p.resetTick - anchor, ATTACK_PERIOD)));
		// Log only: the timer rule with your actual weapon's hit delay (Ayak / Shadow / Kodai), for a hit and for a splash
		// (a splash locks it on the tick after the attack fires).
		int w = weaponId(), whd = weaponHitDelay(w, dNow);
		if (whd > 0)
		{
			int lockHit = fire + whd, lockSplash = fire + 1;
			int tHit = timerPredictFirst(npc, lockHit), tSplash = timerPredictFirst(npc, lockSplash);
			out("prayerHelpJ: T PREDICT2 tag {} with {} d={} (hit delay {}; fire tick assumes Ayak cooldown): timer rule -> hit: lock-on {} first attack {} offset {} | splash: lock-on {} first attack {} offset {} (log only)",
				tag(npc), weaponName(w), dNow, whd, lockHit, tHit, offStr(tHit), lockSplash, tSplash, offStr(tSplash));
		}
		else
			out("prayerHelpJ: T PREDICT2 tag {}: unknown hit delay for {} at d={} (log only)", tag(npc), weaponName(w), dNow);
	}

	@Subscribe
	public void onChatMessage(ChatMessage e)
	{
		try { onChatMessageImpl(e); }
		catch (Throwable t) { reportError("onChatMessage", t); }
	}

	private void onChatMessageImpl(ChatMessage e)
	{
		if (e.getType() != ChatMessageType.GAMEMESSAGE && e.getType() != ChatMessageType.SPAM) return;
		String m = e.getMessage();
		if (m == null) return;
		String low = m.toLowerCase();
		boolean key = low.contains("dead") || low.contains("died") || low.contains("wave") || low.contains("tzkal")
			|| low.contains("prayer") || low.contains("inferno") || low.contains("zuk");
		if (key || flicking) fileOnly("prayerHelpJ: T CHAT \"" + m + "\" at tick " + client.getTickCount());
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied e)
	{
		try { onHitsplatAppliedImpl(e); }
		catch (Throwable t) { reportError("onHitsplatApplied", t); }
	}

	private void onHitsplatAppliedImpl(HitsplatApplied e)
	{
		Actor a = e.getActor();
		Hitsplat h = e.getHitsplat();
		if (a == null || h == null) return;
		if (a == client.getLocalPlayer())
		{
			out("prayerHelpJ: T HIT on ME amount={} type={} at tick {}", h.getAmount(), h.getHitsplatType(), client.getTickCount());
		}
		else if (a instanceof NPC && isLogged((NPC) a))
		{
			int now = client.getTickCount();
			out("prayerHelpJ: T HIT on {} amount={} type={} mine={} at tick {}", tag((NPC) a), h.getAmount(), h.getHitsplatType(),
				h.isMine(), now);
			// Third cooldown signal: your hit shows when its attack fired (hit - hit delay). If that's 2+ ticks after the
			// last attack we detected, both other signals missed one -- correct the cooldown from the hit.
			int hd = ayakHitDelay(distTo((NPC) a));
			if (h.isMine() && hd > 0 && weaponId() == AYAK_ID)
			{
				int est = now - hd;
				if (est >= lastMyFireTick + 2 && est <= now)
				{
					out("prayerHelpJ: T YOU fire inferred from hit: fired ~tick {} (last detected {}) -- graphic and anim both missed it", est, lastMyFireTick);
					lastMyFireTick = est;
					lastMyFireTarget = a;
				}
			}
		}
	}

	@Subscribe
	public void onGraphicChanged(GraphicChanged e)
	{
		try { onGraphicChangedImpl(e); }
		catch (Throwable t) { reportError("onGraphicChanged", t); }
	}

	private void onGraphicChangedImpl(GraphicChanged e)
	{
		Actor a = e.getActor();
		if (!(a instanceof NPC)) return;
		int g = a.getGraphic();
		int now = client.getTickCount();
		Player me = client.getLocalPlayer();
		// Your Ayak attack fired this tick: its graphic lands on YOUR target the tick it fires (every attack, unlike the anim event).
		if ((g == AYAK_FIRE_GFX_HIT || g == AYAK_FIRE_GFX_SPLASH) && me != null && me.getInteracting() == a
			&& weaponId() == AYAK_ID && lastMyFireTick != now)   // weapon, not anim: your anim may not be set yet this tick
		{
			lastMyFireTick = now;
			lastMyFireTarget = a;
			Pred pp = preds.get(((NPC) a).getIndex());
			if (pp != null && pp.npc == a && pp.actualFire < 0 && now >= pp.clickTick) pp.actualFire = now;
			if (isLogged((NPC) a))
				out("prayerHelpJ: T YOU fire at tick {} target={} dist={} weapon={}", now, tag((NPC) a), distTo((NPC) a), weaponId());
		}
		if (g == -1 || !isLogged((NPC) a)) return;
		if ((g == AYAK_FIRE_GFX_HIT || g == AYAK_FIRE_GFX_SPLASH || g == SHADOW_FIRE_GFX || g == KODAI_FIRE_GFX)
			&& me != null && me.getInteracting() == a)
			lastFireOn.put(((NPC) a).getIndex(), new FireSeen((NPC) a, now, g, weaponId(), distTo((NPC) a)));
		out("prayerHelpJ: T GFX on {} graphic={} at tick {}", tag((NPC) a), g, now);
	}

	@Subscribe
	public void onInteractingChanged(InteractingChanged e)
	{
		try { onInteractingChangedImpl(e); }
		catch (Throwable t) { reportError("onInteractingChanged", t); }
	}

	private void onInteractingChangedImpl(InteractingChanged e)
	{
		Actor s = e.getSource();
		if (!(s instanceof NPC) || !isLogged((NPC) s)) return;
		out("prayerHelpJ: T TARGET {} -> {} at tick {} dist={}", tag((NPC) s), who(e.getTarget()), client.getTickCount(), distTo((NPC) s));
		if (e.getTarget() == client.getLocalPlayer())
		{
			logLockCheck((NPC) s, client.getTickCount());  // hit vs splash: which lock-on timing this tag followed
			checkLockOn((NPC) s, client.getTickCount());   // a predicted second-mob tag locking on
			startOnLockOn((NPC) s);                        // the first set mob locking on starts the switching
		}
	}

	@Subscribe
	public void onNpcSpawned(NpcSpawned e)
	{
		try { onNpcSpawnedImpl(e); }
		catch (Throwable t) { reportError("onNpcSpawned", t); }
	}

	private void onNpcSpawnedImpl(NpcSpawned e)
	{
		NPC n = e.getNpc();
		if (n == null || !isLogged(n)) return;
		track(n).spawnTick = client.getTickCount();   // the timer rule counts its first attack from here
		out("prayerHelpJ: T SPAWN {} id={} size={} at {} tick {}", tag(n), n.getId(), sizeOf(n), regionTile(n.getWorldLocation()),
			client.getTickCount());
	}

	@Subscribe
	public void onNpcDespawned(NpcDespawned e)
	{
		try { onNpcDespawnedImpl(e); }
		catch (Throwable t) { reportError("onNpcDespawned", t); }
	}

	private void onNpcDespawnedImpl(NpcDespawned e)
	{
		NPC n = e.getNpc();
		if (n == null) return;
		Track t = tracks.get(n.getIndex());
		if (t != null && t.npc == n) tracks.remove(n.getIndex());
		Pred p = preds.get(n.getIndex());
		if (p != null && p.npc == n) preds.remove(n.getIndex());
		FireSeen fs = lastFireOn.get(n.getIndex());
		if (fs != null && fs.npc == n) lastFireOn.remove(n.getIndex());
		if (fixedStyleOf(n) == null) return;
		out("prayerHelpJ: T DESPAWN {} tick {}", tag(n), client.getTickCount());
	}
}
