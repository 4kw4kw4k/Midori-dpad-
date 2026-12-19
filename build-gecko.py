#!/usr/bin/env python3
import os, re, shutil, subprocess, sys, zipfile, xml.etree.ElementTree as ET
from pathlib import Path
ROOT=Path(__file__).parent
HOME=Path.home()
JAVA_HOME=HOME/'workspace/tools/jdk17'; ANDROID_HOME=HOME/'workspace/tools/android-sdk'
BT=ANDROID_HOME/'build-tools/34.0.0'; ANDROID_JAR=ANDROID_HOME/'platforms/android-34/android.jar'
KOTLINC=HOME/'workspace/tools/kotlinc/bin/kotlinc'
KOTLIN_STDLIB=HOME/'workspace/tools/kotlinc/lib/kotlin-stdlib.jar'
ABI=sys.argv[1] if len(sys.argv)>1 else 'universal'
BUILD=ROOT/'build/gecko'
OUT=ROOT/'files'/('Midori-Dpad-2.0.0.apk' if ABI=='universal' else f'Midori-Dpad-2.2.1-{ABI}.apk')
env=dict(os.environ, JAVA_HOME=str(JAVA_HOME), PATH=str(JAVA_HOME/'bin')+':'+os.environ['PATH'])
def run(cmd, **kw):
    print('+',' '.join(str(c) for c in cmd[:6]),'...' if len(cmd)>6 else '')
    subprocess.run([str(c) for c in cmd], check=True, env=env, **kw)
if BUILD.exists(): shutil.rmtree(BUILD)
(BUILD/'gen').mkdir(parents=True); (BUILD/'classes').mkdir(); (BUILD/'dex').mkdir()
(BUILD/'assets').mkdir(); (BUILD/'libs').mkdir()
# collect AARs
_all={'arm64':ROOT/'gecko/geckoview-arm64-v8a.aar','armv7':ROOT/'gecko/geckoview-armeabi-v7a.aar'}
gecko_aars=list(_all.values()) if ABI=='universal' else [_all[ABI]]
dep_files=sorted((ROOT/'gecko/deps').glob('*'))
exclude={'annotation-1.8.0.jar','collection-1.4.0.jar','kotlinx-coroutines-core-1.7.3.jar','listenablefuture-1.0.jar','lifecycle-common-java8-2.7.0.jar'}
dep_files=[f for f in dep_files if f.name not in exclude]
aars=gecko_aars+[f for f in dep_files if f.suffix=='.aar']
jars=[f for f in dep_files if f.suffix=='.jar']
# extract
extracted=[]
for i,aar in enumerate(aars):
    dest=BUILD/'libs'/f'{i:02d}-{aar.stem}'
    dest.mkdir()
    with zipfile.ZipFile(aar) as z:
        for member in z.namelist():
            target=(dest/member).resolve()
            if not str(target).startswith(str(dest.resolve())+'/') and target!=dest.resolve():
                raise SystemExit(f'chemin hors destination dans {aar}: {member}')
        z.extractall(dest)
    extracted.append(dest)
# manifest merge
NS='http://schemas.android.com/apk/res/android'
ET.register_namespace('android',NS)
app_manifest=ET.parse(ROOT/'app/src/main/AndroidManifest.xml')
root=app_manifest.getroot()
app_el=root.find('application')
app_el.set(f'{{{NS}}}extractNativeLibs','true')
app_el.set(f'{{{NS}}}largeHeap','true')
seen=set()
for el in list(root):
    seen.add((el.tag, el.get(f'{{{NS}}}name')))
app_seen={(el.tag, el.get(f'{{{NS}}}name')) for el in list(app_el)}
extra_packages=[]
for dest in extracted:
    mf=dest/'AndroidManifest.xml'
    if not mf.exists(): continue
    try: lr=ET.parse(mf).getroot()
    except Exception as e: print('manifest parse fail',dest,e); continue
    pkg=lr.get('package')
    if pkg and pkg not in extra_packages: extra_packages.append(pkg)
    for el in list(lr):
        if el.tag=='application':
            for child in list(el):
                key=(child.tag, child.get(f'{{{NS}}}name'))
                if key not in app_seen:
                    # fix relative names
                    name=child.get(f'{{{NS}}}name')
                    if name and name.startswith('.') and pkg:
                        child.set(f'{{{NS}}}name', pkg+name)
                    app_el.append(child); app_seen.add(key)
        elif el.tag in ('uses-sdk',):
            continue
        else:
            key=(el.tag, el.get(f'{{{NS}}}name') or el.get(f'{{{NS}}}glEsVersion'))
            if key not in seen:
                root.insert(list(root).index(app_el), el); seen.add(key)
# Les AAR AndroidX contiennent le placeholder ${applicationId}, normalement
# substitué par Gradle : sans ça, permission/autorité littérales partagées
# avec toute autre app construite pareil (collision à l'installation).
for el in root.iter():
    for k,v in list(el.attrib.items()):
        if '${applicationId}' in v:
            el.set(k, v.replace('${applicationId}', 'fr.brice.midoridpad'))
merged=BUILD/'AndroidManifest.xml'
app_manifest.write(merged, encoding='utf-8', xml_declaration=True)
print('extra packages', extra_packages)
# assets merge (app first, then libs, no overwrite except omni)
shutil.copytree(ROOT/'app/src/main/assets', BUILD/'assets', dirs_exist_ok=True)
for dest in extracted:
    ad=dest/'assets'
    if ad.exists():
        for p in ad.rglob('*'):
            if p.is_file():
                target=BUILD/'assets'/p.relative_to(ad)
                target.parent.mkdir(parents=True, exist_ok=True)
                if not target.exists(): shutil.copy2(p,target)
# resources compile
res_zips=[]
app_res=BUILD/'res-app.zip'
run([BT/'aapt2','compile','--dir',ROOT/'app/src/main/res','-o',app_res])
res_zips.append(app_res)
for i,dest in enumerate(extracted):
    if i==1: continue  # 2e archi Gecko : jni seulement, res/classes identiques
    rd=dest/'res'
    if rd.exists() and any(rd.rglob('*')):
        # skip empty
        if not [p for p in rd.rglob('*') if p.is_file()]: continue
        out=BUILD/f'res-{i}.zip'
        try:
            run([BT/'aapt2','compile','--dir',rd,'-o',out])
            res_zips.append(out)
        except subprocess.CalledProcessError:
            print('res compile failed, skipping',dest)
# link
cmd=[BT/'aapt2','link','-o',BUILD/'unsigned.apk','-I',ANDROID_JAR,
 '--manifest',merged,'--java',BUILD/'gen',
 '--min-sdk-version','29','--target-sdk-version','34',
 '--version-code','10' if ABI=='universal' else '22','--version-name','2.0.0' if ABI=='universal' else '2.2.1',
 '-A',BUILD/'assets','-0','ja',
 '--extra-packages',':'.join(extra_packages),
 '--auto-add-overlay']+res_zips
run(cmd)
# compile kotlin
class_jars=[]
for i,dest in enumerate(extracted):
    if i==1: continue
    cj=dest/'classes.jar'
    if cj.exists(): class_jars.append(cj)
    libs=dest/'libs'
    if libs.exists(): class_jars += list(libs.glob('*.jar'))
class_jars += jars
gen_java=list((BUILD/'gen').rglob('*.java'))
print('gen java',len(gen_java))
run([JAVA_HOME/'bin/javac','--release','8','-cp',ANDROID_JAR,'-d',BUILD/'classes']+gen_java)
cp=':'.join(str(p) for p in [ANDROID_JAR, BUILD/'classes', KOTLIN_STDLIB]+class_jars)
kt_files=list((ROOT/'app/src/main/java').rglob('*.kt'))
# AdBlock.kt unused now but keep? exclude to avoid dead code confusion
kt_files=[f for f in kt_files if f.name!='AdBlock.kt']
run([KOTLINC,'-classpath',cp,'-jvm-target','1.8','-no-stdlib','-d',BUILD/'classes.jar']+kt_files)
run([JAVA_HOME/'bin/jar','cf',BUILD/'r.jar','-C',BUILD/'classes','.'])
# dex
dex_inputs=[BUILD/'classes.jar',BUILD/'r.jar',KOTLIN_STDLIB]+class_jars
run([BT/'d8','--lib',ANDROID_JAR,'--min-api','29','--output',BUILD/'dex']+dex_inputs)
# assemble apk
shutil.copy(BUILD/'unsigned.apk', BUILD/'with-dex.apk')
with zipfile.ZipFile(BUILD/'with-dex.apk','a',zipfile.ZIP_DEFLATED) as z:
    for dex in sorted((BUILD/'dex').glob('*.dex')):
        z.write(dex, dex.name); print('dex',dex.name,dex.stat().st_size)
    added=set()
    for dest in extracted:
        jni=dest/'jni'
        if jni.exists():
            for so in jni.rglob('*.so'):
                arc='lib/'+str(so.relative_to(jni))
                if arc not in added:
                    z.write(so,arc); added.add(arc)
    print('native libs',sorted(added))
run([BT/'zipalign','-f','4',BUILD/'with-dex.apk',BUILD/'aligned.apk'])
OUT.parent.mkdir(exist_ok=True)
run([BT/'apksigner','sign','--ks',HOME/'workspace/tools/s60-debug.keystore',
 '--ks-pass','pass:android','--key-pass','pass:android','--out',OUT,BUILD/'aligned.apk'])
run([BT/'apksigner','verify','--verbose','--print-certs',OUT])
run([BT/'aapt2','dump','badging',OUT])
print('APK',OUT,OUT.stat().st_size)
