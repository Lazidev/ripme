package com.rarchives.ripme.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import javax.swing.DefaultListModel;
import javax.swing.JTable;

import org.junit.jupiter.api.Test;

public class MainWindowQueueHistoryColumnsTest {

    @Test
    public void queueShowsPriorDownloadCountsBetweenUrlAndForce() throws IOException {
        new MainWindow(true);
        History history = MainWindow.downloadHistory();

        HistoryEntry prior = new HistoryEntry();
        prior.url = "https://queue-columns.example/post?id=42";
        prior.timesDownloaded = 2;
        prior.count = 15;
        HistoryEntry emptyRun = new HistoryEntry();
        emptyRun.url = "https://queue-columns.example/empty";
        emptyRun.timesDownloaded = 3;
        emptyRun.count = 0;
        HistoryEntry displacedPrior = displace(history, prior);
        HistoryEntry displacedEmpty = displace(history, emptyRun);

        DefaultListModel<Object> queue = MainWindow.getQueueListModel();
        queue.clear();
        queue.addElement(new QueueEntry(
                "https://queue-columns.example/post?id=42&utm_source=twitter", true, 10, "b"));
        queue.addElement(new QueueEntry("https://queue-columns.example/empty", false));
        queue.addElement(new QueueEntry("https://queue-columns.example/new", false));

        try {
            JTable table = MainWindow.getQueueTable();
            assertEquals(List.of("URL", "D#", "Files", "Force", "Overwrite", "Prefix", "Max"), columnNames(table));
            assertEquals(MainWindow.QUEUE_COL_TIMES, column(table, "D#"));
            assertEquals(MainWindow.QUEUE_COL_FILES, column(table, "Files"));
            assertEquals(MainWindow.QUEUE_COL_FILES + 1, column(table, "Force"));

            assertEquals(Integer.class, table.getColumnClass(MainWindow.QUEUE_COL_TIMES));
            assertEquals(Integer.class, table.getColumnClass(MainWindow.QUEUE_COL_FILES));
            assertFalse(table.isCellEditable(0, MainWindow.QUEUE_COL_TIMES));
            assertFalse(table.isCellEditable(0, MainWindow.QUEUE_COL_FILES));
            assertTrue(table.isCellEditable(0, column(table, "Force")));

            assertEquals(2, number(table, 0, MainWindow.QUEUE_COL_TIMES));
            assertEquals(15, number(table, 0, MainWindow.QUEUE_COL_FILES));
            assertEquals(Boolean.TRUE, table.getValueAt(0, column(table, "Force")));
            assertEquals("b", table.getValueAt(0, MainWindow.QUEUE_COL_PREFIX));
            assertEquals(10, number(table, 0, column(table, "Max")));

            assertEquals(3, number(table, 1, MainWindow.QUEUE_COL_TIMES));
            assertEquals(0, number(table, 1, MainWindow.QUEUE_COL_FILES));

            assertEquals(0, number(table, 2, MainWindow.QUEUE_COL_TIMES));
            assertEquals(0, number(table, 2, MainWindow.QUEUE_COL_FILES));

            table.getModel().setValueAt(99, 0, MainWindow.QUEUE_COL_TIMES);
            table.getModel().setValueAt(99, 0, MainWindow.QUEUE_COL_FILES);
            assertEquals(2, number(table, 0, MainWindow.QUEUE_COL_TIMES));
            assertEquals(15, number(table, 0, MainWindow.QUEUE_COL_FILES));
        } finally {
            history.remove(prior);
            history.remove(emptyRun);
            restore(history, displacedPrior);
            restore(history, displacedEmpty);
        }
    }

    private static HistoryEntry displace(History history, HistoryEntry entry) {
        HistoryEntry existing = history.findByUrl(entry.url);
        if (existing != null) {
            history.remove(existing);
        }
        history.add(entry);
        return existing;
    }

    private static void restore(History history, HistoryEntry entry) {
        if (entry != null) {
            history.add(entry);
        }
    }

    private static List<String> columnNames(JTable table) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < table.getColumnCount(); i++) {
            names.add(table.getColumnName(i));
        }
        return names;
    }

    private static int column(JTable table, String name) {
        for (int i = 0; i < table.getColumnCount(); i++) {
            if (name.equals(table.getColumnName(i))) {
                return i;
            }
        }
        throw new AssertionError("Missing column " + name);
    }

    private static int number(JTable table, int row, int column) {
        return ((Number) table.getValueAt(row, column)).intValue();
    }
}
