#!/usr/bin/env python3
"""Apply YouTube Me's interface and build integration to the pinned Flow sources."""
import argparse
from pathlib import Path
import shutil
import subprocess


CUSTOM = Path(__file__).resolve().parent
SHARED = CUSTOM.parent / "smarttube-custom"


def replace(source, old, new):
    if source.count(old) != 1:
        raise ValueError(f"Expected one occurrence: {old}")
    return source.replace(old, new)


def home_page():
    source = (SHARED / "youtube_ui.html").read_text(encoding="utf-8")
    source = replace(source, '<title>YouTube Me</title>', '<title>YouTube Me Flow</title>')
    # The native bridge belongs only to this packaged page. Remote images and fonts can still load.
    source = replace(source, '<head>', '''<head>
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline' https://fonts.googleapis.com; font-src https://fonts.gstatic.com; img-src https: data:; base-uri 'none'; form-action 'none'; frame-src 'none'">''')
    source = replace(source, 'بحث يوتيوب باستخدام محرك SmartTube', 'بحث يوتيوب باستخدام Flow')
    source = replace(source, 'height:calc(100dvh - 76px)', 'height:calc(100vh - 76px);height:calc(100dvh - 76px)')
    source = replace(source, "videos=[], query='', timer=null, loadedHome=false", "videos=[], homeVideos=[], query='', timer=null")
    source = replace(source, "b.addEventListener('click',()=>{mode='home';filter=c.channelId;highlightNav();updateHeading();showChips();render();focus(firstCard()||firstChip());});", "b.addEventListener('click',()=>openChannel(c.channelId));")
    source = replace(source, "function goHome(){", """function openChannel(id){
  if(!channels.some(c=>c.channelId===id))return;
  mode='home';filter=id;query='';search.value='';closeSuggestions();videos=homeVideos;
  updateHeading();showChips();render();focus(firstCard()||firstChip());
}
window.appOpenChannel=openChannel;
function goHome(){""")
    source = replace(source, "channels=d.channels||[];if(mode!=='home')return;\n      videos=d.videos||[];loadedHome=true;showChips();render();", """channels=d.channels||[];homeVideos=d.videos||[];
      if(mode==='subscriptions'){render();return;}
      if(mode!=='home')return;
      videos=homeVideos;showChips();render();""")
    source = replace(source, "else if(d.type==='history'&&mode==='history'){videos=d.videos||[];render();}", "else if(d.type==='history'&&mode==='history'){videos=d.videos||[];render();if(d.error)notice(d.error);}")
    source = replace(source, "const q=search.value.trim();if(!q)return;", "const q=search.value.trim().slice(0,256);if(!q)return;search.value=q;")
    source = replace(source, 'id="search"', 'id="search" maxlength="256"')
    return source


def loading_view():
    source = (SHARED / "YoutubeMeLoadingView.java").read_text(encoding="utf-8")
    source = replace(source, 'package com.liskovsoft.smartyoutubetv2.tv.ui.mod.leanback.misc;', 'package io.github.aedev.flow.ui.tv.curated;')
    for name in ('android.view.Gravity', 'android.view.ViewGroup', 'android.widget.FrameLayout'):
        source = replace(source, f'import {name};\n', '')
    source = replace(source, '        loadAnimation();', '        loadAnimation();\n        startedNanos = System.nanoTime();')
    source = replace(source, 'getVisibility() == VISIBLE && isAttachedToWindow()', 'isShown() && getWindowVisibility() == VISIBLE && isAttachedToWindow()')
    source = source[:source.index('    public static void setup(')].rstrip() + '\n}\n'
    return source


def install(flow):
    subprocess.run(["git", "apply", "--check", str(CUSTOM / "flow.patch")], cwd=flow, check=True)
    subprocess.run(["git", "apply", str(CUSTOM / "flow.patch")], cwd=flow, check=True)
    main = flow / "app" / "src" / "main"
    package = main / "java" / "io" / "github" / "aedev" / "flow" / "ui" / "tv" / "curated"
    package.mkdir(parents=True, exist_ok=True)
    for name in ('CuratedFlowApp.kt', 'CuratedCatalog.kt'):
        shutil.copyfile(CUSTOM / name, package / name)
    (package / "YoutubeMeLoadingView.java").write_text(loading_view(), encoding="utf-8")
    assets = main / "assets"
    (assets / "curated_flow_home.html").write_text(home_page(), encoding="utf-8")
    shutil.copyfile(SHARED / "loading.json", assets / "ytme_loading.json")
    for drawable in ('ytme_icon.xml', 'ytme_banner.xml'):
        shutil.copyfile(SHARED / drawable, main / "res" / "drawable" / drawable)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("flow_source", type=Path)
    install(parser.parse_args().flow_source.resolve())
