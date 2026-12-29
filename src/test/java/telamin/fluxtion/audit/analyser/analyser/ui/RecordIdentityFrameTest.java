package telamin.fluxtion.audit.analyser.analyser.ui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.awt.GraphicsEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.swing.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static telamin.fluxtion.audit.analyser.analyser.ui.AsyncOpenInterleavingFrameTest.*;

/** Actual filtered table-to-topology wiring, with a hidden frame and isolated settings. */
class RecordIdentityFrameTest {
    @Test void filteringAndSortingDoNotRenumberRecords(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        Path file = Files.writeString(tmp.resolve("DEMO-records.yaml"), log("DEMO-a") + log("DEMO-b") + log("DEMO-c"));
        try (var f = new Frame(tmp)) {
            onEdt(() -> assertTrue(f.ex.render("open", Map.of("log",file.toString())).ok()));
            awaitLoaded(f.ex);
            onEdt(() -> {
                var panel = (LogTablePanel) field(f.frame,"tablePanel");
                var table = panel.table();
                var model = table.getModel();
                int column = -1;
                for(int i=0;i<model.getColumnCount();i++) if(model.getColumnName(i).equals("recordIndex")) column=i;
                assertTrue(column>=0,"a visible zero-based recordIndex column must exist");
                assertEquals(Integer.class, model.getColumnClass(column));
                var sorter = (javax.swing.table.TableRowSorter<?>)table.getRowSorter();
                sorter.setRowFilter(new RowFilter<Object,Integer>() {
                    @Override public boolean include(Entry<?,? extends Integer> entry) { return entry.getIdentifier()>0; }
                });
                sorter.setSortKeys(List.of(new RowSorter.SortKey(column, SortOrder.DESCENDING)));
                assertEquals(2,table.getRowCount());
                assertEquals(2,table.getValueAt(0,table.convertColumnIndexToView(column)));
                assertEquals(1,table.getValueAt(1,table.convertColumnIndexToView(column)));
                assertTrue(panel.selectModelRow(2));
                var topology = (TopologyPanel) field(f.frame,"topologyPanel");
                String status = topology.statusComponent().getToolTipText();
                assertNotNull(status);
                assertTrue(status.contains("recordIndex 2"),"topology must name the original record, not filtered position: "+status);
                assertFalse(status.contains("event 1 /"),"a view position must not look like a different record number");
                assertFalse(f.frame.isVisible());
            });
        }
    }
}
