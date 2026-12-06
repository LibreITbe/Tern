#!/usr/bin/env python3
"""Generates the widget's layout variants from the two hand-written layouts, so they can't drift:

  tern_widget.xml      -> tern_widget_clear.xml
  tern_widget_row.xml  -> tern_widget_row_compact.xml, tern_widget_row_clear.xml,
                          tern_widget_row_compact_clear.xml

"clear" = white text with a shadow, for widgets set to 40 % opacity or less (RemoteViews can't
set a text shadow from code). "compact" = smaller rows. Run after editing the two sources:
  python3 android/scripts/gen-widget-layouts.py
"""
import pathlib
import re

LAYOUT = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/res/layout"
SHADOW = ('android:shadowColor="#B3000000"\n{i}android:shadowRadius="4"\n{i}android:shadowDy="1"\n{i}')


def clear(xml: str) -> str:
    def repl(m):
        indent, colour = m.group(1), m.group(2)
        value = "#E6FFFFFF" if colour == "widget_muted" else "#FFFFFFFF"
        return f'{indent}{SHADOW.format(i=indent)}android:textColor="{value}"'
    return re.sub(r'( +)android:textColor="@color/(widget_\w+)"', repl, xml)


def compact(xml: str) -> str:
    for a, b in [
        ('android:minHeight="64dp"', 'android:minHeight="52dp"'),
        ('android:paddingTop="6dp"', 'android:paddingTop="3dp"'),
        ('android:paddingBottom="6dp"', 'android:paddingBottom="3dp"'),
        ('android:layout_width="40dp"\n        android:layout_height="40dp"', 'android:layout_width="32dp"\n        android:layout_height="32dp"'),
        ('android:textSize="15sp"', 'android:textSize="14sp"'),
        ('android:textSize="14sp"\n            android:maxLines', 'android:textSize="13sp"\n            android:maxLines'),
        ('android:layout_marginTop="2dp"', 'android:layout_marginTop="0dp"'),
        ('android:layout_width="48dp"\n        android:layout_height="48dp"\n        android:padding="12dp"',
         'android:layout_width="44dp"\n        android:layout_height="44dp"\n        android:padding="11dp"'),
    ]:
        assert a in xml, a
        xml = xml.replace(a, b)
    return xml


def write(name: str, source: str, xml: str) -> None:
    xml = re.sub(r"<!--.*?-->\n", f"<!-- Generated from {source} by android/scripts/gen-widget-layouts.py: edit that file. -->\n", xml, count=1, flags=re.S)
    (LAYOUT / name).write_text(xml)


widget = (LAYOUT / "tern_widget.xml").read_text()
row = (LAYOUT / "tern_widget_row.xml").read_text()
write("tern_widget_clear.xml", "tern_widget.xml", clear(widget))
write("tern_widget_row_compact.xml", "tern_widget_row.xml", compact(row))
write("tern_widget_row_clear.xml", "tern_widget_row.xml", clear(row))
write("tern_widget_row_compact_clear.xml", "tern_widget_row.xml", clear(compact(row)))
