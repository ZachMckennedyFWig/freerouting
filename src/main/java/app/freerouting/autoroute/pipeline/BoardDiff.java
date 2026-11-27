package app.freerouting.autoroute.pipeline;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Via;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.trace.PolylineTrace;
import app.freerouting.core.library.Padstack;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Polyline;
import java.util.ArrayList;
import java.util.List;

/**
 * What a change of a board did since its last snapshot, in a form that can be applied to another
 * copy of the same board: the items removed (by id and their state before the change) and the
 * traces and vias inserted (by their geometry and rules).
 *
 * <p>Applying it removes the same items and inserts new traces and vias with the same geometry,
 * which reproduces the change exactly when the removed items are still there unchanged. A change
 * that touched anything other than traces and vias cannot be captured.
 */
final class BoardDiff {

  private record Removed(int id, Class<?> type, IntBox box) {}

  private sealed interface Inserted permits InsertedTrace, InsertedVia {
    int violations();
  }

  private record InsertedTrace(
      Polyline polyline,
      int layer,
      int halfWidth,
      int[] nets,
      int clearanceClass,
      FixedState fixedState,
      int violations)
      implements Inserted {}

  private record InsertedVia(
      int padstackId,
      String padstackName,
      Point center,
      int[] nets,
      int clearanceClass,
      FixedState fixedState,
      boolean attachAllowed,
      boolean escapeVia,
      int escapeViaSmdLayer,
      int violations)
      implements Inserted {}

  private final List<Removed> removed;
  private final List<Inserted> inserted;

  private BoardDiff(List<Removed> removed, List<Inserted> inserted) {
    this.removed = removed;
    this.inserted = inserted;
  }

  /**
   * The changes of {@code board} since its last snapshot, or null if they cannot be captured (no
   * snapshot, or items other than traces and vias changed).
   */
  static BoardDiff capture(RoutingBoard board) {
    List<Item> before = new ArrayList<>();
    List<Item> after = new ArrayList<>();
    if (!board.changesSinceSnapshot(before, after)) {
      return null;
    }
    List<Removed> removed = new ArrayList<>();
    for (Item old : before) {
      if (!(old instanceof PolylineTrace || old instanceof Via)) {
        return null;
      }
      removed.add(new Removed(old.getId(), old.getClass(), old.boundingBox()));
    }
    List<Inserted> inserted = new ArrayList<>();
    for (Item added : after) {
      if (added instanceof PolylineTrace trace && trace.getClass() == PolylineTrace.class) {
        inserted.add(
            new InsertedTrace(
                trace.polyline(),
                trace.getLayer(),
                trace.getHalfWidth(),
                trace.netNumbers.clone(),
                trace.clearanceClassIndex(),
                trace.getFixedState(),
                trace.clearanceViolations().size()));
      } else if (added instanceof Via via && via.getClass() == Via.class) {
        inserted.add(
            new InsertedVia(
                via.getPadstack().id,
                via.getPadstack().name,
                via.getCenter(),
                via.netNumbers.clone(),
                via.clearanceClassIndex(),
                via.getFixedState(),
                via.attachAllowed,
                via.isEscapeVia,
                via.escapeViaSmdLayer,
                via.clearanceViolations().size()));
      } else {
        return null;
      }
    }
    return new BoardDiff(List.copyOf(removed), List.copyOf(inserted));
  }

  /** Whether every item this diff removes is on {@code board} as it was when the diff was taken. */
  boolean appliesTo(RoutingBoard board) {
    for (Removed ref : removed) {
      Item now = board.getItem(ref.id());
      if (now == null || now.getClass() != ref.type() || !sameBox(ref.box(), now.boundingBox())) {
        return false;
      }
    }
    return true;
  }

  /**
   * Applies this diff to {@code board}, which the caller has snapshotted. Returns false (leaving
   * the board for the caller to undo) if an item cannot be removed or inserted, or an inserted item
   * has more clearance violations than where the diff was taken.
   */
  boolean applyTo(RoutingBoard board) {
    for (Removed ref : removed) {
      board.removeItem(board.getItem(ref.id()));
      if (board.getItem(ref.id()) != null) {
        return false; // deletion forbidden
      }
    }
    List<Item> created = new ArrayList<>();
    for (Inserted added : inserted) {
      Item item = create(board, added);
      if (item == null) {
        return false;
      }
      board.insertItem(item);
      created.add(item);
    }
    for (int i = 0; i < created.size(); i++) {
      if (created.get(i).clearanceViolations().size() > inserted.get(i).violations()) {
        return false;
      }
    }
    return true;
  }

  private static Item create(RoutingBoard board, Inserted added) {
    if (added instanceof InsertedTrace t) {
      return new PolylineTrace(
          t.polyline(),
          t.layer(),
          t.halfWidth(),
          t.nets().clone(),
          t.clearanceClass(),
          0,
          0,
          t.fixedState(),
          board);
    }
    InsertedVia v = (InsertedVia) added;
    Padstack padstack = board.library.padstacks.get(v.padstackId());
    if (padstack == null || !padstack.name.equals(v.padstackName())) {
      return null;
    }
    Via via =
        new Via(
            padstack,
            v.center(),
            v.nets().clone(),
            v.clearanceClass(),
            0,
            0,
            v.fixedState(),
            v.attachAllowed(),
            board);
    via.isEscapeVia = v.escapeVia();
    via.escapeViaSmdLayer = v.escapeViaSmdLayer();
    return via;
  }

  /** IntBox does not define equals: compares the corners. */
  private static boolean sameBox(IntBox a, IntBox b) {
    if (a == null || b == null) {
      return a == b;
    }
    return a.ll.x == b.ll.x && a.ll.y == b.ll.y && a.ur.x == b.ur.x && a.ur.y == b.ur.y;
  }
}
