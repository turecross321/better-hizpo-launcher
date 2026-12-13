#!/usr/bin/env python3
"""Fetch driving routes on the development machine, never on the head unit."""
import argparse, json, math, os, random, re, sys, time, urllib.parse, urllib.request
from pathlib import Path

def get(url, params):
    req = urllib.request.Request(url + '?' + urllib.parse.urlencode(params), headers={'User-Agent':'hizpo-route-corpus/1.0'})
    with urllib.request.urlopen(req, timeout=30) as f: return json.load(f)

def coord(s):
    try:
        a, b = map(float, s.split(','))
        if not (-90 <= a <= 90 and -180 <= b <= 180): raise ValueError()
        return a, b
    except ValueError:
        r = get('https://nominatim.openstreetmap.org/search', {'q':s,'format':'jsonv2','limit':1})
        if not r: raise ValueError('Address not found: ' + s)
        return float(r[0]['lat']), float(r[0]['lon'])

def decode(s):
    out, i, lat, lon = [], 0, 0, 0
    while i < len(s):
        vals = []
        for _ in range(2):
            v, shift = 0, 0
            while True:
                b = ord(s[i])-63; i += 1; v |= (b & 31) << shift; shift += 5
                if b < 32: break
            vals.append(~(v >> 1) if v & 1 else v >> 1)
        lat += vals[0]; lon += vals[1]; out.append([lat/1e5,lon/1e5])
    return out

def add(points, steps, coords, kind, street, distance, exit_no=0):
    if not coords: return
    if points and points[-1] == coords[0]:
        index = len(points)-1; points.extend(coords[1:])
    else:
        index = len(points); points.extend(coords)
    steps.append({'index':index,'type':kind,'street':street or '', 'distance_m':round(distance,1),'exit':exit_no or 0})

def osrm(origin, dest):
    a,b = coord(origin),coord(dest)
    url = 'https://router.project-osrm.org/route/v1/driving/{},{};{},{}'.format(a[1],a[0],b[1],b[0])
    data = get(url, {'steps':'true','overview':'false','geometries':'geojson'})
    if data.get('code') != 'Ok': raise ValueError('OSRM: '+data.get('message', data.get('code','unknown')))
    r=data['routes'][0]; points=[]; steps=[]
    types={'depart':'depart','arrive':'destination','roundabout':'roundabout','rotary':'roundabout','roundabout turn':'roundabout','fork':'fork','on ramp':'on-ramp','off ramp':'off-ramp','merge':'merge','new name':'name-change','continue':'straight','end of road':'turn','turn':'turn'}
    for leg in r['legs']:
        for s in leg['steps']:
            m=s['maneuver']; kind=types.get(m['type'],m['type'].replace(' ','-')); mod=m.get('modifier','')
            if mod == 'uturn': kind='u-turn'
            elif mod and kind in ('turn','fork','on-ramp','off-ramp','merge'): kind += '-'+mod.replace(' ','-')
            add(points,steps,[[p[1],p[0]] for p in s['geometry']['coordinates']],kind,s.get('name',''),s['distance'],m.get('exit',0))
    return {'source':'osrm','length_m':round(r['distance'],1),'polyline':points,'steps':steps}

def google(origin,dest,key):
    data=get('https://maps.googleapis.com/maps/api/directions/json',{'origin':origin,'destination':dest,'mode':'driving','key':key})
    if data.get('status') != 'OK': raise ValueError('Google Directions status: '+data.get('status','unknown'))
    r=data['routes'][0]; points=[]; steps=[]
    for leg in r['legs']:
        for s in leg['steps']:
            street=' '.join(re.sub(r'<[^>]+>',' ',s.get('html_instructions','')).split())
            add(points,steps,decode(s['polyline']['points']),s.get('maneuver','straight'),street,s['distance']['value'])
    return {'source':'google-directions','length_m':sum(leg['distance']['value'] for leg in r['legs']),'polyline':points,'steps':steps}

def write(origin,dest,path,source,key):
    route=google(origin,dest,key) if source=='google' else osrm(origin,dest)
    if len(route['polyline'])<2: raise ValueError('Route has fewer than two points')
    route.update({'version':1,'name':path.stem.replace('-',' ').title()})
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(json.dumps(route,ensure_ascii=False,separators=(',',':'))+'\n',encoding='utf-8')
    print('{}: {:.0f} m, {} steps ({})'.format(path,route['length_m'],len(route['steps']),route['source']),flush=True)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('origin',nargs='?'); p.add_argument('destination',nargs='?'); p.add_argument('-o','--output',type=Path)
    p.add_argument('--source',choices=['auto','google','osrm'],default='auto'); p.add_argument('--batch',type=int)
    p.add_argument('--tiles',type=Path); p.add_argument('--output-dir',type=Path,default=Path('launcher/app/src/test/resources/routes')); p.add_argument('--seed',type=int,default=42)
    a=p.parse_args(); key=os.environ.get('GOOGLE_MAPS_API_KEY'); source=a.source
    if source in ('auto','google') and not key:
        print('GOOGLE_MAPS_API_KEY missing; falling back to OSRM public demo.',file=sys.stderr); source='osrm'
    elif source=='auto': source='google'
    if a.batch:
        if not a.tiles: p.error('--batch requires --tiles')
        tiles=[]
        for f in sorted(a.tiles.glob('14_*_*.pbf')):
            m=re.fullmatch(r'14_(\d+)_(\d+)\.pbf',f.name)
            if m: tiles.append(tuple(map(int,m.groups())))
        if not tiles: raise ValueError('No 14_x_y.pbf tiles found')
        rng=random.Random(a.seed)
        def point():
            x,y=rng.choice(tiles); x+=rng.uniform(.12,.88); y+=rng.uniform(.12,.88)
            return '{:.6f},{:.6f}'.format(math.degrees(math.atan(math.sinh(math.pi*(1-2*y/16384)))),x/16384*360-180)
        for i in range(a.batch):
            try: write(point(),point(),a.output_dir/('route-%02d.json'%(i+1)),source,key)
            except (OSError,ValueError) as e: print('route %d failed: %s'%(i+1,e),file=sys.stderr)
            time.sleep(.15)
    else:
        if not a.origin or not a.destination or not a.output: p.error('origin, destination and --output are required unless --batch is used')
        write(a.origin,a.destination,a.output,source,key)
if __name__=='__main__':
    try: main()
    except (OSError,ValueError) as e: print('route fetch failed: '+str(e),file=sys.stderr); sys.exit(1)
