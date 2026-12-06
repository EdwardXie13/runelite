package net.runelite.client.plugins.prayerHelpJ;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Shape;
import javax.inject.Inject;
import net.runelite.api.NPC;
import net.runelite.api.Point;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayUtil;

/**
 * Tag-timing test aid: above each tracked Jal-Xil / Jal-Zek / test mob, shows where it is in its 4-tick attack
 * cycle ("attacked 2 ago, next in 2"), so you can tag it at a chosen point in the cycle. Orange on its attack tick.
 */
class PrayerHelpJTestOverlay extends Overlay
{
	private final PrayerHelpJPlugin plugin;

	@Inject
	private PrayerHelpJTestOverlay(PrayerHelpJPlugin plugin)
	{
		this.plugin = plugin;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_SCENE);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		int now = plugin.tick();
		for (PrayerHelpJPlugin.Track t : plugin.testTracks())
		{
			NPC npc = t.npc;
			if (npc == null || npc.isDead()) continue;
			String text;
			Color c;
			if (t.attackAnim < 0)
			{
				text = "learning attack anim";
				c = Color.LIGHT_GRAY;
			}
			else if (t.lastAttackTick < 0 || now - t.lastAttackTick > 8)
			{
				text = "not attacking";
				c = Color.LIGHT_GRAY;
			}
			else
			{
				int since = now - t.lastAttackTick;
				text = "attacked " + since + " ago, next in " + Math.max(0, 4 - since);
				c = since == 0 ? Color.ORANGE : Color.WHITE;
			}
			Point p = npc.getCanvasTextLocation(g, text, npc.getLogicalHeight() + 40);
			if (p != null) OverlayUtil.renderTextLocation(g, p, text, c);
		}
		// Go / no-go for the second mob: hull green (tag now) or red, with GO (X) / Go in (X) above it.
		for (NPC npc : plugin.secondCandidates())
		{
			String[] st = plugin.secondStatus(npc);
			if ("wait".equals(st[1])) continue;   // can't judge (not switching yet / out of range): show nothing
			Color c = "go".equals(st[1]) ? Color.GREEN : Color.RED;
			Shape hull = npc.getConvexHull();
			if (hull != null) OverlayUtil.renderPolygon(g, hull, c);
			Point p = npc.getCanvasTextLocation(g, st[0], npc.getLogicalHeight() + 70);
			if (p != null) OverlayUtil.renderTextLocation(g, p, st[0], c);
		}
		return null;
	}
}
