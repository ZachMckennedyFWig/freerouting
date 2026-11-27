package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.io.specctra.DsnTestFixtures;
import app.freerouting.rules.NetClass;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The optimizer takes over a candidate's result by applying its {@link BoardDiff} to the real
 * board. Applied to another copy of the same board, the diff must reproduce the change exactly.
 */
class BoardDiffTest {

  private static RoutingBoard loadBoard() {
    BoardReadResult result =
        DsnReader.readBoard(DsnTestFixtures.openResource("Issue508-DAC2020_bm01.dsn"), null, null);
    assertInstanceOf(BoardReadResult.Success.class, result);
    return (RoutingBoard) ((BoardReadResult.Success) result).board();
  }

  /** The class and bounding box of every trace and via, in a comparable order. */
  private static List<String> copper(RoutingBoard board) {
    TreeSet<String> items = new TreeSet<>();
    for (Item item : board.getItems()) {
      if (item instanceof Trace || item instanceof app.freerouting.board.model.items.Via) {
        IntBox box = item.boundingBox();
        items.add(
            item.getClass().getSimpleName()
                + " "
                + item.firstLayer()
                + " "
                + box.ll.x
                + ","
                + box.ll.y
                + ","
                + box.ur.x
                + ","
                + box.ur.y);
      }
    }
    return new ArrayList<>(items);
  }

  private static Trace insertTraceBetweenTwoPins(RoutingBoard board) {
    List<Pin> pins = new ArrayList<>(board.getPins());
    Pin first = pins.get(0);
    Pin second =
        pins.stream()
            .filter(pin -> pin != first && pin.getNetNumber(0) == first.getNetNumber(0))
            .findFirst()
            .orElseThrow();
    int netNumber = first.getNetNumber(0);
    NetClass netClass = board.rules.nets.get(netNumber).getNetClass();
    return board.insertTraceWithoutCleaning(
        new Polyline(first.getCenter(), second.getCenter()),
        first.firstLayer(),
        netClass.getTraceHalfWidth(first.firstLayer()),
        new int[] {netNumber},
        netClass.getTraceClearanceClass(),
        FixedState.UNFIXED);
  }

  @Test
  void appliedToAnotherCopyTheDiffReproducesTheChange() {
    RoutingBoard source = loadBoard();
    Trace existing = insertTraceBetweenTwoPins(source);
    // Both boards hold the trace; then it is removed and another inserted on the source only.
    RoutingBoard target = source.deepCopy();
    assertEquals(copper(source), copper(target));

    source.generateSnapshot();
    source.removeItem(source.getItem(existing.getId()));
    Trace added = insertTraceBetweenTwoPins(source);
    assertNotNull(added);
    BoardDiff diff = BoardDiff.capture(source);
    assertNotNull(diff);

    assertTrue(diff.appliesTo(target));
    target.generateSnapshot();
    assertTrue(diff.applyTo(target));
    target.popSnapshot();
    assertEquals(copper(source), copper(target));

    // The removed trace is gone now: the diff no longer applies to the target.
    assertFalse(diff.appliesTo(target));
  }

  @Test
  void nothingToCaptureWithoutSnapshot() {
    assertNull(BoardDiff.capture(loadBoard()));
  }
}
