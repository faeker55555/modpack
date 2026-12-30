package dev.faekpack.bootstrap;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GraphicsEnvironment;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.BorderFactory;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;

/**
 * Lightweight optional Swing splash dialog shown while downloading mods on desktop launches.
 * Automatically becomes a no-op in headless / server / CI environments.
 */
public final class ProgressWindow implements AutoCloseable {
    private final JFrame frame;
    private final JLabel statusLabel;
    private final JProgressBar bar;

    private ProgressWindow(JFrame frame, JLabel statusLabel, JProgressBar bar) {
        this.frame = frame;
        this.statusLabel = statusLabel;
        this.bar = bar;
    }

    public static ProgressWindow openIfSupported(boolean enabled, String title) {
        if (!enabled || GraphicsEnvironment.isHeadless()) {
            return new ProgressWindow(null, null, null);
        }
        try {
            AtomicReference<ProgressWindow> ref = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                JFrame f = new JFrame(title);
                f.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
                f.setResizable(false);

                JPanel panel = new JPanel(new BorderLayout(8, 8));
                panel.setBorder(BorderFactory.createEmptyBorder(14, 18, 14, 18));
                panel.setPreferredSize(new Dimension(440, 92));

                JLabel lbl = new JLabel("Checking FaekPack manifest...");
                JProgressBar pb = new JProgressBar(0, 100);
                pb.setStringPainted(true);
                pb.setIndeterminate(true);

                panel.add(lbl, BorderLayout.NORTH);
                panel.add(pb, BorderLayout.CENTER);
                f.setContentPane(panel);
                f.pack();
                f.setLocationRelativeTo(null);
                f.setVisible(true);
                ref.set(new ProgressWindow(f, lbl, pb));
            });
            return ref.get();
        } catch (Throwable ignored) {
            return new ProgressWindow(null, null, null);
        }
    }

    public void update(String text, int percent, boolean indeterminate) {
        if (frame == null) return;
        SwingUtilities.invokeLater(() -> {
            statusLabel.setText(text);
            bar.setIndeterminate(indeterminate);
            if (!indeterminate) {
                bar.setValue(Math.max(0, Math.min(100, percent)));
            }
        });
    }

    @Override
    public void close() {
        if (frame == null) return;
        SwingUtilities.invokeLater(() -> {
            frame.setVisible(false);
            frame.dispose();
        });
    }
}
