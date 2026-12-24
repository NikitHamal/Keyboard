#!/usr/bin/env python3
"""Builds app/src/main/assets/lexicon/english_lexicon.tsv.

Produces a compact, frequency-ranked offline English lexicon for
`np.com.nepalikeyboard.engine.EnglishLexicon`.

Format (UTF-8 TSV, one word per line, sorted by frequency descending):

    word<TAB>frequency

Rules:
- All keys are lowercase ASCII `[a-z']` (length 1..24) so `CompactTrie`
  fan-out stays tiny and lookups remain lock-free and allocation-free.
- Frequencies are relative (curated bands from 100000 down to 100), matching
  the log-scaled ranking in `CandidateEngine`.
- Compressed asset size must stay well under 500 KB.

Run:
    python3 tools/generate_english_lexicon.py          # writes the asset
    python3 tools/generate_english_lexicon.py --check  # validates, writes nothing
"""

from __future__ import annotations

import gzip
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_PATH = os.path.join(ROOT, "app", "src", "main", "assets", "lexicon", "english_lexicon.tsv")
KEY_RE = re.compile(r"^[a-z']{1,24}$")
MAX_COMPRESSED_BYTES = 500 * 1024

# ---------------------------------------------------------------------------
# Curated frequency bands (highest to lowest). Within each band, words are
# ordered roughly by everyday frequency and assigned slightly decaying scores
# so ranking stays deterministic and smooth.
# ---------------------------------------------------------------------------

BANDS: list[tuple[int, int, str]] = [
    # Tier 1: Ultra-high-frequency function words, pronouns, core verbs
    (100000, 75000, """
        the be to of and a in that have i it for not on with he as you do at
        this but his by from they we say her she or an will my one all would
        there their what so up out if about who get which go me when make can
        like time no just him know take people into year your good some could
        them see other than then now look only come its over think also back
        after use two how our work first well way even new want because any
        these give day most us are was were been has had did does doing is am
    """),

    # Tier 2: Very common contractions, everyday verbs, greetings, messaging
    (74000, 50000, """
        don't can't won't it's i'm you're we're they're that's there's what's
        who's let's didn't doesn't isn't aren't wasn't weren't haven't hasn't
        hadn't couldn't wouldn't shouldn't i've you've we've they've i'll
        you'll he'll she'll we'll they'll i'd you'd he'd she'd we'd they'd
        he's she's here's where's ain't
        hello hi hey thanks thank please sorry okay ok yes yeah nope sure
        great nice fine awesome cool love miss hope wish need feel help
        call text send message chat email phone number address name home
        house room family friend friends mom dad mother father brother sister
        wife husband son daughter baby child children kid kids boy girl man
        men woman women person guy guys team group everyone everybody someone
        somebody anyone anybody nobody everything something anything nothing
        always never sometimes often usually maybe probably really very much
        many more less few little big small large long short tall high low
        old young early late fast slow easy hard best better worse bad right
        wrong true false real full empty open close free busy ready done
        today tomorrow yesterday tonight morning afternoon evening night week
        month year minute minutes hour hours second seconds moment soon later
        before during while since until still already yet again too almost
        enough quite rather pretty super totally actually basically literally
        definitely certainly probably obviously especially usually finally
        quickly slowly carefully easily simply directly clearly exactly
        find found tell told ask asked try tried leave left keep kept let
        begin began seem seemed turn turned start started show showed hear
        heard play played run ran move moved live lived believe believed hold
        held bring brought happen happened write wrote provide provided sit
        sat stand stood lose lost pay paid meet met include included continue
        set learn learned change changed lead led understand understood watch
        watched follow followed stop stopped create created speak spoke read
        allow allowed add added spend spent grow grew open opened walk walked
        win won offer offered remember remembered consider appear buy bought
        wait waited serve served die died expect built build stay stayed fall
        fell cut reach reached kill remain suggest raise pass sell sold
        require report decide pull break broke pick picked wear wore
        choose chose drive drove eat ate drink drank sleep slept wake woke
        send sent receive received achieve achieved check checked share shared
        save saved join joined plan planned visit visited travel traveled
    """),

    # Tier 3: Common everyday nouns, adjectives, places, work, school, tech
    (49000, 25000, """
        world life hand part place case point government company system
        program question number problem fact idea thing things way ways
        school college university class student students teacher teachers
        study exam test grade book books page paper pen note notes homework
        office job career business project meeting schedule calendar deadline
        manager boss client customer service product market price cost money
        bank cash card payment bill account budget salary income profit tax
        store shop mall restaurant cafe hotel airport station bus train car
        bike taxi road street city town village country state area region
        park garden beach mountain river lake forest island bridge building
        hospital clinic doctor nurse medicine health care patient pain fever
        food water coffee tea milk juice bread rice meat fish chicken fruit
        apple banana orange mango dinner lunch breakfast snack pizza burger
        cake sugar salt oil soup salad kitchen table chair bed door window
        floor wall roof light lamp fan air wind rain snow sun moon star sky
        cloud weather storm fire ice earth tree flower grass animal dog cat
        bird horse cow
        computer laptop phone mobile screen keyboard mouse internet wifi
        network data file folder photo picture image video audio music song
        movie film game app software hardware code website link page search
        login password username profile account settings update download
        upload install delete copy paste print click tap swipe scroll type
        battery charger cable camera speaker headphone bluetooth cloud server
        memory storage backup sync error bug fix feature version release
        color red blue green yellow black white gray grey brown pink purple
        orange gold silver dark bright clean dirty hot cold warm cool dry wet
        soft hard heavy light strong weak loud quiet fast quick slow smooth
        rough sharp flat round square straight wide narrow deep shallow thick
        thin rich poor cheap expensive safe dangerous healthy sick tired
        hungry thirsty happy sad angry scared excited bored surprised proud
        sorry glad nervous calm funny serious kind nice sweet smart clever
        brave honest polite rude lazy active careful careless simple complex
        normal special common rare popular famous local global national
        international public private personal social modern ancient future
        past present current recent previous next last final main major
        minor basic extra single double total whole half quarter middle center
        top bottom front back side left right north south east west inside
        outside above below under over between among through across around
        along near far close away ahead behind together alone
        zero one two three four five six seven eight nine ten eleven twelve
        thirteen fourteen fifteen sixteen seventeen eighteen nineteen twenty
        thirty forty fifty sixty seventy eighty ninety hundred thousand
        million billion first second third fourth fifth sixth seventh eighth
        ninth tenth
        monday tuesday wednesday thursday friday saturday sunday
        january february march april may june july august september october
        november december
        spring summer autumn fall winter
        body head face eye eyes ear ears nose mouth tooth teeth lip lips
        neck shoulder arm arms elbow wrist finger fingers thumb chest heart
        stomach back hip leg legs knee foot feet toe toes skin hair blood
        bone brain mind soul voice breath smile laugh cry tear tears
        clothes shirt pants jeans dress skirt coat jacket sweater shoes boots
        socks hat cap scarf gloves belt bag backpack wallet purse watch ring
        glasses umbrella key keys lock
    """),

    # Tier 4: Rich general vocabulary, Nepal/South Asia bilingual English terms,
    # academic, professional, and frequently misspelled words
    (24000, 8000, """
        nepal nepali kathmandu pokhara lalitpur bhaktapur biratnagar birgunj
        butwal dharan hetauda janakpur nepalgunj itahari chitwan mustang
        manang annapurna everest himalaya himalayas lumbini patan thamel
        dashain tihar holi losar teej momo dal bhat tarkari chiya khaja
        esewa khalti fonepay ncell ntc rupee rupees paisa ropani aana bigha
        kattha bikram sambat
        ability able abroad absence absolute absolutely absorb abstract abuse
        academic accept acceptable acceptance access accessible accident
        accommodate accommodation accompany accomplish accordance account
        accurate accurately accuse achieve achievement acid acknowledge
        acquire across act action active activity actor actress actual
        actually adapt addition additional address adequate adjust adjustment
        administration admire admit adopt adult advance advanced advantage
        adventure advertise advertisement advice advise affair affect afford
        afraid africa african afternoon afterward again against age agency
        agenda agent aggressive ago agree agreement agriculture ahead aid aim
        air aircraft airline airport alarm album alcohol alert alien align
        alive all allege allow allowance ally almost alone along alongside
        already also alter alternative although altogether always amazing
        ambition ambulance america american among amount analysis analyze
        ancient angel anger angle angry animal ankle anniversary announce
        announcement annoy annual another answer anticipate anxiety anxious
        any anybody anymore anyone anything anyway anywhere apart apartment
        apologize apology apparent apparently appeal appear appearance
        appetite applaud apple application apply appoint appointment
        appreciate appreciation approach appropriate approval approve
        approximate approximately architect architecture archive area argue
        argument arise arm armed army around arrange arrangement arrest
        arrival arrive arrow art article artificial artist artistic ash
        ashamed asia asian aside ask asleep aspect assault assert assess
        assessment asset assign assignment assist assistance assistant
        associate association assume assumption assure astonish athlete
        athletic atmosphere atom attach attachment attack attempt attend
        attendance attention attitude attorney attract attraction attractive
        attribute auction audience audio audit august aunt author authority
        auto automatic automatically automobile autumn available avenue
        average avoid awake award aware awareness away awful awkward axis
        baby bachelor back background backpack backup backward bacteria bad
        badge badly bag baggage bake baker balance balcony ball ballet
        balloon ballot ban banana band bandage bang bank banker banking
        bankrupt banner bar barbecue barber bare barely bargain bark barn
        barrel barrier base baseball basement basic basically basis basket
        basketball bat bath bathroom battery battle bay beach beam bean bear
        beard beast beat beautiful beautifully beauty because become bed
        bedroom bee beef beer before beg begin beginner beginning behalf
        behave behavior behind being belief believe bell belong below belt
        bench bend beneath benefit beside besides best bet betray better
        between beyond bias bicycle bid big bike bill billion bin bind
        biology bird birth birthday biscuit bit bite bitter black blade blame
        blank blanket blast blaze bleed blend bless blind blink block blog
        blond blood bloom blossom blow blue bluff blunt blur blush board
        boast boat body boil bold bolt bomb bond bone bonus book bookshelf
        boom boost boot booth border bore bored boring born borrow boss both
        bother bottle bottom bounce bound boundary bouquet bow bowl box
        boycott boyfriend brain brake branch brand brass brave bread break
        breakfast breast breath breathe breed breeze brew brick bride bridge
        brief briefly bright brilliant bring broad broadcast broccoli broke
        broken broker bronze broom brother brown browse browser brush bubble
        buck bucket bud buddy budget buffalo buffer bug build builder
        building bulb bulk bull bullet bulletin bump bunch bundle burden
        bureau burger burial burn burst bury bus bush business businessman
        busy butcher butter butterfly button buy buyer buzz bye
        cab cabbage cabin cabinet cable cafe cafeteria cage cake calculate
        calculation calendar calf call calm calorie camel camera camp
        campaign campus can canal cancel cancer candidate candle candy cane
        cannon canoe canopy canvas canyon cap capable capacity cape capital
        captain caption capture car carbon card cardboard care career careful
        carefully careless cargo carpenter carpet carriage carrier carrot
        carry cart cartoon carve case cash cashier casino cast castle casual
        cat catalog catch category cater cathedral catholic cattle cause
        caution cautious cave cease ceiling celebrate celebration celebrity
        cell cellar cellular cement cemetery census cent center central
        century ceramic cereal ceremony certain certainly certificate certify
        chain chair chairman chalk challenge chamber champion championship
        chance change channel chaos chapter character characteristic
        characterize charge charity charm chart charter chase chat cheap
        cheat check cheek cheer cheese chef chemical chemist chemistry cheque
        cherry chess chest chew chick chicken chief child childhood chilly
        chimney chin china chinese chip chocolate choice choir choke choose
        chop chord chorus chosen chronic chunk church cigar cigarette cinema
        circle circuit circular circulate circumstance circus cite citizen
        citizenship city civic civil civilian civilization claim clamp clan
        clap clarify clarity clash clasp class classic classical classify
        classmate classroom clause claw clay clean cleaner clear clearly
        clerk clever click client cliff climate climb clinic clinical clip
        clock clockwise clone close closely closet cloth clothe clothes
        clothing cloud cloudy clove clown club clue clumsy cluster clutch
        coach coal coalition coast coastal coat cobweb cock cocktail cocoa
        coconut code coffee coffin coil coin coincide cold collaborate
        collapse collar colleague collect collection collective collector
        college collision colonel colonial colony color colorful column comb
        combat combination combine come comedy comfort comfortable comic
        command commander comment commentary commerce commercial commission
        commit commitment committee commodity common commonly communicate
        communication community commute compact companion company comparable
        compare comparison compartment compass compel compensate compete
        competition competitive competitor complain complaint complement
        complete completely complex complexity compliance complicate
        complicated compliment comply component compose composer composition
        compound comprehensive compress comprise compromise compute computer
        conceal concede conceive concentrate concentration concept concern
        concerned concert conclude conclusion concrete condemn condition
        conduct conductor cone confer conference confess confidence confident
        confine confirm confirmation conflict conform confront confuse
        confused confusion congratulate congratulations congress connect
        connection conquer conscience conscious consciousness consecutive
        consensus consent consequence consequently conservation conservative
        consider considerable considerably consideration consist consistent
        console consolidate constant constantly constitute constitution
        constrain constraint construct construction consult consultant
        consume consumer consumption contact contain container contaminate
        contemplate contemporary contend content contest context continent
        continual continue continuous contract contradict contrary contrast
        contribute contribution control controversial controversy convenience
        convenient convention conventional conversation convert convey
        convict conviction convince cook cookie cool cooperate cooperation
        cooperative coordinate cop cope copper copy copyright coral cord core
        cork corn corner corporate corporation correct correction correctly
        correlate correspond correspondence corridor corrupt corruption cost
        costly costume cosy cottage cotton couch cough could council counsel
        counselor count counter counterpart countless country countryside
        county couple coupon courage courageous course court courtesy cousin
        cover coverage cow coward cozy crab crack cradle craft cram crane
        crash crate crawl crazy cream create creation creative creativity
        creator creature credential credible credit creek creep crew cricket
        crime criminal crimson cripple crisis crisp criterion critic critical
        criticism criticize crop cross crouch crow crowd crowded crown crude
        cruel cruise crumb crumble crunch crush crust cry crystal cub cube
        cucumber cuddle cue cuff cuisine cultivate cultural culture cup
        cupboard curb cure curiosity curious curl currency current currently
        curriculum curry curse curtain curve cushion custom customer customs
        cut cute cycle cyclist cylinder
        dad daddy daily dairy dam damage damp dance dancer danger dangerous
        dare dark darken darkness darling dart dash data database date
        daughter dawn day daylight daytime dead deadline deadly deaf deal
        dealer dean dear death debate debris debt debut decade decay decent
        decide decision decisive deck declare decline decorate decoration
        decrease dedicate deduce deed deep deeply deer defeat defend
        defendant defense defensive deficit define definite definitely
        definition degree delay delegate delete deliberate delicate delicious
        delight deliver delivery demand democracy democrat democratic
        demonstrate denial dense density dent dental dentist deny depart
        department departure depend dependent depict deploy deposit depress
        depressed depression depth deputy derive descend describe description
        desert deserve design designer desirable desire desk desperate
        despite dessert destination destroy destruction detail detailed
        detect detection detective detector determine develop developer
        development device devil devise devote devour diabetes diagnose
        diagnosis diagram dial dialect dialogue diamond diaper diary dice
        dictate dictionary die diet differ difference different differently
        difficult difficulty dig digest digital dignity dilemma diligent
        dilute dim dime dimension diminish dine dinner dinosaur dip diploma
        diplomat direct direction directly director directory dirt dirty
        disability disable disabled disagree disappear disappoint
        disappointed disappointment disaster disc discard discern discharge
        discipline disclose discount discourage discover discovery discreet
        discriminate discrimination discuss discussion disease disgrace
        disguise disgust dish dishwasher disk dislike dismiss disorder
        dispatch display dispose dispute disregard disrupt dissolve distance
        distant distinct distinction distinguish distort distract distress
        distribute distribution district disturb dive diverse diversity
        divide dividend divine division divorce dizzy do dock doctor
        doctrine document documentary dodge dog doll dollar dolphin domain
        dome domestic dominant dominate donate donation done donkey donor
        doom door doorstep doorway dorm dose dot double doubt dough dove
        down download downstairs downtown downward doze dozen draft drag
        dragon drain drama dramatic dramatically drape drastic draw drawer
        drawing dread dream dreary dress drift drill drink drip drive driver
        driveway drizzle drop drought drown drug drum drunk dry dual dub duck
        duct due duel duet dull dumb dump dumpling dune dungeon duplicate
        durable duration during dusk dust dusty duty dwarf dwell dwelling dye
        dynamic
        each eager eagle ear earl early earn earnest earnings earth
        earthquake ease easily east eastern easy eat echo ecology economic
        economics economist economy ecosystem edge edible edit edition editor
        educate education educational educator effect effective effectively
        efficiency efficient effort egg ego eight eighteen eighth eighty
        either elaborate elbow elder elderly elect election electric
        electrical electricity electronic electronics elegant element
        elementary elephant elevate elevator eleven eligible eliminate elite
        else elsewhere email embark embarrass embarrassed embarrassment
        embassy embed embody embrace embroider emerge emergency emotion
        emotional emperor emphasis emphasize empire employ employee employer
        employment empower empty enable enact enclose encounter encourage
        encyclopedia end endanger endeavor ending endless endorse endure
        enemy energy enforce engage engagement engine engineer engineering
        english enhance enjoy enjoyable enjoyment enormous enough enquire
        enrich enroll ensure entail enter enterprise entertain entertainment
        enthusiasm enthusiastic entire entirely entitle entity entrance entry
        envelope environment environmental envy episode equal equality
        equally equation equip equipment equity equivalent era erase erect
        erode erosion error erupt escape escort especially essay essence
        essential essentially establish establishment estate estimate eternal
        ethic ethical ethnic europe european evacuate evaluate evaluation
        evaporate eve even evening event eventually ever every everybody
        everyday everyone everything everywhere evidence evident evil evoke
        evolution evolve exact exactly exaggerate exam examination examine
        example exceed excel excellence excellent except exception excess
        excessive exchange excite excited excitement exciting exclaim exclude
        exclusive excuse execute execution executive exercise exhaust exhibit
        exhibition exile exist existence exit exotic expand expansion expect
        expectation expedition expel expend expense expensive experience
        experiment expert expertise expire explain explanation explicit
        explode exploit explore explosion export expose exposure express
        expression exquisite extend extension extensive extent exterior
        external extinct extra extract extraordinary extreme extremely eye
        eyebrow eyelash eyelid eyewitness
        fable fabric face facilitate facility fact factor factory faculty
        fade fail failure faint fair fairly fairy faith faithful fake falcon
        fall false fame familiar family famine famous fan fancy fantastic
        fantasy far fare farewell farm farmer farming fascinate fashion
        fashionable fast fasten fat fatal fate father fatigue fault favor
        favorable favorite fax fear feasible feast feat feather feature
        february federal federation fee feed feedback feel feeling fellow
        female feminine fence ferry fertile festival fetch fever few fiber
        fiction field fierce fifteen fifth fifty fig fight fighter figure
        file fill film filter filth final finally finance financial find
        finding fine finger finish finite fir fire firearm firefighter
        fireplace firework firm firmly first fiscal fish fisherman fist fit
        fitness five fix fixture flag flake flame flank flap flare flash
        flask flat flatter flavor flaw flee fleece fleet flesh flexible flick
        flight fling flip flirt float flock flood floor flora flour flourish
        flow flower flu fluctuate fluent fluid flush flute flutter fly foam
        focal focus fog foggy foil fold folder folk follow follower following
        fond font food fool foolish foot football footprint footstep for
        forbid force forecast forehead foreign foreigner forest forever forge
        forget forgive fork form formal format formation former formula forth
        fortnight fortress fortunate fortunately fortune forty forum forward
        fossil foster foul found foundation founder fountain four fourteen
        fourth fowl fox fraction fracture fragile fragment fragrance frail
        frame framework france frank frankly frantic fraud fray freak free
        freedom freely freeze freezer freight french frequency frequent
        frequently fresh freshman fret friction friday fridge friend friendly
        friendship fright frighten fringe frog from front frontier frost
        frown frozen fruit frustrate frustration fry fuel fulfill full fully
        fume fun function fund fundamental funeral fungus funnel funny fur
        furious furnace furnish furniture further furthermore fury fuse
        fusion fuss futile future fuzzy
        gadget gain galaxy gallery gallon gallop gamble game gang gap garage
        garbage garden garlic garment gas gasoline gasp gate gather gauge
        gaunt gauze gaze gear gel gem gender gene general generally generate
        generation generous genetic genius genre gentle gentleman gently
        genuine geography geology geometry germ german germany gesture get
        ghost giant gift gifted giggle ginger giraffe girl girlfriend give
        given glacier glad glamour glance gland glare glass glasses gleam
        glide glimmer glimpse glitter global globe gloom gloomy glorious
        glory gloss glove glow glue gnaw go goal goat god goddess gold golden
        golf gone good goodbye goodness goods goose gorgeous gorilla gospel
        gossip got govern government governor gown grab grace graceful grade
        gradual gradually graduate graduation grain gram grammar grand
        grandchild granddaughter grandfather grandma grandmother grandpa
        grandparent grandson granite grant grape graph graphic grasp grass
        grateful gratitude grave gravel gravity gravy gray graze grease great
        greatly greed greedy green greenhouse greet greeting grey grid grief
        grieve grill grim grin grind grip grit groan grocer grocery groom
        groove grope gross ground group grove grow growth grub grudge
        gruesome grumble grunt guarantee guard guardian guess guest guidance
        guide guideline guild guilt guilty guitar gulf gull gulp gum gun guru
        gush gust gut guy gym gymnasium gymnastics
        habit habitat hack hail hair haircut hairdresser hairy half hall
        hallway halt ham hamburger hammer hammock hamper hand handbag
        handbook handful handicap handkerchief handle handsome handwriting
        handy hang happen happily happiness happy harbor hard harden hardly
        hardship hardware hardy hare harm harmful harmless harmony harness
        harp harsh harvest haste hasten hasty hat hatch hate hatred haul
        haunt have haven hawk hay hazard haze hazy he head headache heading
        headline headquarters heal health healthy heap hear hearing heart
        heartache heartbeat hearth hearty heat heater heaven heavenly heavy
        heckle hectic hedge heel heft height heighten heir helicopter hell
        hello helmet help helper helpful helpless hemisphere hemp hen hence
        her herb herd here heritage hero heroic heroine hers herself hesitate
        hey hi hidden hide hierarchy high highlight highly highway hike hill
        hilly him himself hind hinder hinge hint hip hire his historian
        historic historical history hit hitch hive hoarse hobby hockey hoe
        hog hoist hold holder hole holiday hollow holly holy home homeland
        homeless homemade homesick hometown homework honest honestly honesty
        honey honeymoon honor honorable hood hoof hook hoop hop hope hopeful
        hopeless horizon horizontal horn horrible horror horse horseback
        hospital hospitalize host hostage hostel hostile hot hotel hound hour
        hourly house household housewife housing hover how however howl hub
        huddle hug huge hull hum human humane humanity humble humid humidity
        humiliate humor humorous hump hunch hundred hunger hungry hunk hunt
        hunter hurdle hurl hurricane hurry hurt husband hush husk husky hut
        hybrid hydrant hydraulic hygiene hymn hype hyphen hypnosis hypothesis
        hysterical
        ice iceberg icicle icon icy idea ideal identical identification
        identify identity ideology idiom idiot idle idol if igloo ignite
        ignorance ignorant ignore ill illegal illness illuminate illusion
        illustrate illustration image imaginary imagination imagine imitate
        immature immediate immediately immense immerse immigrant immigrate
        immigration imminent immune impact impair impart impatient impeach
        impede impel imperative imperfect imperial implement implicate
        implicit imply import importance important impose impossible impress
        impression impressive imprint imprison improper improve improvement
        impulse in inability inaccessible inaccurate inactive inadequate
        inappropriate inaudible inaugurate inbound inbox incapable incentive
        inch incident incline include including inclusion inclusive income
        incoming incompatible incomplete inconsistent inconvenient
        incorporate incorrect increase increasingly incredible incur indeed
        indefinite indent independence independent index india indian
        indicate indication indicator indict indifferent indigenous indirect
        individual indoor induce indulge industrial industry inefficient
        inevitable inexpensive infant infect infection infer inferior
        infinite infinity inflame inflate inflation inflict influence
        influenza inform informal information informative infrastructure
        infringe infuse ingenious ingredient inhabit inhabitant inhale
        inherent inherit inhibit initial initially initiate initiative inject
        injection injure injury injustice ink inland inlet inmate inn inner
        innocence innocent innovate innovation innovative input inquire
        inquiry insane insect insert inside insight insist inspect inspection
        inspector inspiration inspire install installation instance instant
        instantly instead instinct institute institution instruct instruction
        instructor instrument insufficient insulate insult insurance insure
        intact intake integral integrate integrity intellect intellectual
        intelligence intelligent intend intense intensify intensity intensive
        intent intention interact interaction interactive intercept
        interchange interest interested interesting interface interfere
        interior intermediate internal international internet interpret
        interpretation interrupt intersection interval intervene interview
        intimate intimidate into intricate intrigue introduce introduction
        intrude intuition invade invalid invaluable invasion invent invention
        inventor inventory inverse invest investigate investigation investor
        invisible invitation invite invoke involve inward iris iron irony
        irregular irrelevant irresistible irrigate irritable irritate island
        isolate isolation issue it italian italy item iterate its itself ivory
        ivy
        jab jack jacket jade jagged jail jam january japan japanese jar
        jargon jasmine jaw jay jazz jealous jealousy jeans jeep jeer jelly
        jellyfish jerk jersey jest jet jewel jewelry jib jigsaw jingle job
        jockey jog join joint joke jolly jolt journal journalism journalist
        journey joy joyful joyous jubilant judge judgment judicial judo jug
        juggle juice juicy july jumble jump junction june jungle junior junk
        junta jury just justice justify jut juvenile
        kaleidoscope kangaroo karaoke karate karma kayak kebab keen keep
        keeper keg kelp kennel kept kernel kerosene ketchup kettle key
        keyboard keyhole keynote keyword khaki kick kid kidnap kidney kill
        killer kiln kilo kilogram kilometer kimono kin kind kindergarten
        kindle kindly kindness kindred king kingdom kink kiss kit kitchen
        kite kitten kiwi knack knapsack knead knee kneel knelt knew knickers
        knife knight knit knob knock knoll knot know knowing knowledge known
        knuckle koala kudos
        lab label labor laboratory lace lack lacquer lad ladder lade laden
        ladle lady lag lagoon laid lain lair lake lamb lame lament lamp lance
        land landing landlord landmark landscape lane language languish
        lantern lap lapel lapse laptop lard large largely larva laser lash
        lass lasso last latch late lately latent later lateral latest lather
        latin latitude latter lattice laugh laughter launch launder laundry
        laurel lava lavender lavish law lawn lawsuit lawyer lax lay layer
        layman layout lazy lead leader leadership leaf leaflet league leak
        lean leap learn learned learner learning lease leash least leather
        leave lecture ledge ledger lee leek leer left leg legacy legal legend
        legendary legible legion legislation legislative legislator
        legislature legitimate leisure lemon lemonade lend length lengthen
        lengthy lenient lens lent lentil leopard leotard less lessen lesser
        lesson lest let lethal letter lettuce level lever levy lewd liable
        liar libel liberal liberate liberty librarian library license lick
        lid lie lieutenant life lifeless lifestyle lifetime lift light
        lighten lighter lighthouse lightly lightning like likelihood likely
        liken likewise liking lilac lily limb lime limelight limit limitation
        limited limp line linear linen liner linger linguist lining link lion
        lip lipstick liquid liquor lisp list listen listener lit literacy
        literal literally literary literature liter litre litter little live
        livelihood lively liver livestock livid living lizard load loaf loan
        loath loathe lobby lobe lobster local locality locate location lock
        locker locket locomotive locus lodge loft lofty log logic logical
        logistics logo loin loiter loll lollipop lone lonely lonesome long
        longevity longing longitude look loom loop loose loosen loot lop lord
        lore lorry lose loser loss lost lot lotion lottery loud loudly lounge
        louse lousy lout love lovely lover low lower loyal loyalty lozenge
        lubricate lucid luck lucky lucrative ludicrous lug luggage lukewarm
        lull lullaby lumber luminous lump lunar lunch luncheon lung lunge
        lurch lure lurk lush lust luster lustre lute luxury lyric
        macaroni machine machinery mackerel mad madam madden made magazine
        maggot magic magical magician magistrate magnet magnetic magnificent
        magnify magnitude magpie mahogany maid maiden mail mailbox main
        mainland mainly mainstream maintain maintenance maize majestic
        majesty major majority make maker makeup making malaria male malice
        malicious malign mall mallet malnutrition malt mama mammal mammoth
        man manage management manager mandate mandatory mane maneuver manga
        mangle mango mangrove manhood mania maniac manicure manifest
        manipulate mankind manner manor mansion mantle manual manufacture
        manure manuscript many map maple mar marathon marble march mare
        margin marginal marigold marine marital maritime mark marker market
        marketing marketplace marmalade maroon marquee marriage married
        marrow marry marsh marshal martial martyr marvel marvelous masculine
        mash mask mason masquerade mass massacre massage massive mast master
        masterpiece mat match mate material maternal math mathematics matrix
        matron matter mattress mature maturity maul mauve maxim maximum may
        maybe mayor maze me meadow meager meal mean meaning meaningful
        meaningless means meantime meanwhile measles measure measurement meat
        mechanic mechanical mechanism medal meddle media mediate medical
        medication medicine medieval mediocre meditate medium meek meet
        meeting mega melancholy mellow melody melon melt member membership
        membrane memento memo memoir memorable memorandum memorial memorize
        memory men menace mend mental mentality mention mentor menu
        merchandise merchant merciful mercury mercy mere merely merge merit
        mermaid merry mesh mess message messenger messy metal metaphor meteor
        meter method metre metric metro metropolis metropolitan mice micro
        microphone microscope microwave mid midday middle midnight midst
        midway midwife might mighty migrate migration mild mildew mile
        mileage milestone militant military milk mill millennium millimeter
        million millionaire mime mimic mince mind mindful mine mineral mingle
        mini miniature minimal minimize minimum mining minister ministry
        minor minority mint minus minute miracle miraculous mirage mire
        mirror mirth misbehave miscarriage miscellaneous mischief mischievous
        misconduct miserable misery misfortune misgiving misguide mishap
        mislead mismatch misplace miss missile missing mission missionary
        mist mistake mistaken mister mistress misty misunderstand misuse mite
        mitigate mitten mix mixer mixture moan moat mob mobile mobility
        mobilize mock mode model moderate modern modernize modest modify
        module moist moisture molar mold mole molecule molest mollusk molt
        mom moment momentary momentum monarch monarchy monastery monday money
        mongrel monitor monk monkey monopoly monotonous monster monstrous
        month monthly monument mood moody moon moonlight moor moose mop moral
        morale morality morbid more moreover morgue morning moron morph
        morsel mortal mortality mortar mortgage mortify mosaic mosque
        mosquito moss most mostly motel moth mother motion motivate
        motivation motive motor motorcycle motorist motto mound mount
        mountain mourn mouse moustache mouth move movement movie mow much
        muck mucus mud muddy muff muffin muffle mug muggy mulberry mule
        multiple multiply multitude mum mumble mummy mumps munch mundane
        municipal mural murder murmur muscle muscular museum mush mushroom
        music musical musician musk muslin mussel must mustang mustard muster
        musty mutant mutate mute mutiny mutter mutton mutual muzzle my myself
        mystery mystic mystical myth mythology
        nab nag nail naive naked name namely nap nape napkin narcissism
        narrate narrative narrator narrow nasal nasty nation national
        nationality native natural naturally nature naught naughty nausea
        nautical naval nave navigate navigation navy near nearby nearly neat
        neatly nebula necessary necessity neck necklace necktie nectar need
        needle needless needy negate negative neglect negligible negotiate
        negotiation neighbor neighborhood neither neon nephew nerve nervous
        nest nestle net network neural neurosis neuter neutral never
        nevertheless new newborn newcomer newly news newsletter newspaper
        next nib nibble nice nicely niche nick nickel nickname niece night
        nightclub nightmare nil nimble nine nineteen ninety ninth nip nipple
        nitrate nitrogen no nobility noble nobody nocturnal nod node noise
        noisy nomad nominal nominate nomination none nonsense noodle nook
        noon noose nor norm normal normally north northeast northern
        northwest nose nostril not notable notably notch note notebook
        nothing notice noticeable notify notion notorious notwithstanding
        nought noun nourish novel novelist novelty november novice now
        nowadays nowhere nozzle nuance nuclear nucleus nude nudge nugget
        nuisance null numb number numeral numeric numerous nun nurse nursery
        nurture nut nutmeg nutrient nutrition nutritious nutshell nuzzle
        nylon nymph
        oak oar oasis oat oath oatmeal obedience obedient obey obese obesity
        obeying object objection objective obligation oblige oblique
        obliterate oblivion oblivious oblong obnoxious obscene obscure
        observance observation observe observer obsess obsession obsolete
        obstacle obstinate obstruct obtain obvious obviously occasion
        occasional occasionally occupant occupation occupy occur occurrence
        ocean oclock october octopus odd odds odor odour of off offend
        offense offensive offer offering office officer official offset
        offspring often ogre oh oil oily ointment ok okay old olive olympic
        omega omelet omelette omen ominous omit on once one oneself ongoing
        onion online only onset onto onward ooze opal opaque open opener
        opening openly opera operate operation operative operator opinion
        opium opponent opportunity oppose opposite opposition oppress opt
        optic optical optics optimal optimism optimistic option optional
        opulent or oracle oral orange orbit orchard orchestra orchid ordain
        ordeal order orderly ordinal ordinary ore organ organic organism
        organization organize orient oriental orientation origin original
        originally originate ornament orphan orthodox oscillate ostrich other
        otherwise otter ought ounce our ours ourselves oust out outbreak
        outcome outcry outdated outdoor outer outfit outgoing outing outlaw
        outlet outline outlook output outrage outrageous outreach outset
        outside outsider outskirts outstanding outward oval ovary ovation
        oven over overall overcoat overcome overdue overflow overhang
        overhaul overhead overhear overlap overload overlook overnight
        overpass overrate override overrun oversee overshadow oversight overt
        overtake overthrow overtime overture overturn overview overwhelm owe
        owl own owner ownership ox oxygen oyster ozone
        pace pacific pack package packet pact pad paddle padlock pagan page
        pageant pagoda paid pail pain painful paint painter painting pair
        palace palate pale palette pall pallet palm palpable palpitate paltry
        pamper pamphlet pan pancake pancreas panda pane panel pang panic
        panorama pant panther pantry pants papa papaya paper paperwork
        parable parachute parade paradigm paradise paradox paragraph parallel
        paralyze parameter paramount paranoia parasite parcel parch pardon
        pare parent parish park parking parliament parlor parody parole
        parrot parry parse parsley parsnip part partial partially participant
        participate particle particular particularly parting partisan
        partition partly partner partnership party pass passage passenger
        passerby passion passionate passive passport password past pasta
        paste pastel pastime pastor pastry pasture pat patch patent paternal
        path pathetic pathology pathway patience patient patio patrol patron
        patter pattern paunch pauper pause pave pavement pavilion paw pawn
        pay payable payment pea peace peaceful peach peacock peak peal peanut
        pear pearl peasant peat pebble pecan peck peculiar pedal peddle
        pedestal pedestrian pediatric pedigree peek peel peep peer peeve peg
        pelican pellet pelt pelvis pen penal penalty penance pencil pendant
        pending pendulum penetrate penguin peninsula penitent pennant penny
        pension pensive pentagon people pep pepper peppermint per perceive
        percent percentage perception perch percolate percussion perennial
        perfect perfection perfectly perform performance performer perfume
        perhaps peril perimeter period periodic periodical perish perk
        permanent permeate permission permit perpetual perplex persecute
        persevere persist persistent person personal personality personally
        personnel perspective persuade persuasion pertinent perturb peruse
        pervade perverse pervert pest pester pesticide pet petal petition
        petrify petrol petroleum petty pew phantom pharmacy phase pheasant
        phenomenon phial philanthropist philosophy phobia phone phonetic
        phony photo photograph photographer photography phrase physical
        physician physics physique pianist piano piazza pick picket pickle
        picnic picture picturesque pie piece pier pierce pig pigeon pigment
        pike pile pilgrim pill pillar pillow pilot pimp pimple pin pinch pine
        pineapple ping pink pinnacle pint pioneer pious pipe pipeline pique
        piracy pirate pistol piston pit pitch pitcher piteous pitfall pith
        pitiable pitiful pitiless pity pivot pixel pizza placard place
        placid plagiarism plague plaid plain plaintiff plait plan plane
        planet plank planner plant plantation planter plaque plasma plaster
        plastic plate plateau platform platinum platoon platter plausible
        play player playful playground plaza plea plead pleasant please
        pleasure pleat pledge plenty pliable plight plod plop plot plough
        plow ploy pluck plug plum plumb plumber plume plump plunder plunge
        plural plus plush ply plywood poach pocket pod podium poem poet
        poetic poetry poignant point pointer pointless poise poison poke
        poker polar pole police policeman policy polish polite political
        politician politics poll pollen pollute pollution polo polyester
        polygon polyp pomegranate pomp pompous pond ponder pony poodle pool
        poor pop popcorn pope poplar popular popularity populate population
        porcelain porch pore pork porous porridge port portable portal
        portend porter portfolio portion portrait portray pose posh position
        positive possess possession possible possibly post postage postal
        poster posterior posterity postman postpone posture pot potato potent
        potential potion pottery pouch poultry pounce pound pour pout poverty
        powder power powerful practical practically practice practise
        practitioner prairie praise pram prance prank prawn pray prayer
        preach preamble precarious precaution precede precedent precious
        precipice precise precisely precision preclude predator predecessor
        predict prediction predominant preface prefer preferable preference
        prefix pregnant prejudice preliminary prelude premature premier
        premise premium preoccupation prepare preposition prescribe
        prescription presence present presentation preservation preserve
        preside president press pressure prestige presume presuppose pretend
        pretense pretension pretty prevail prevalent prevent previous
        previously prey price priceless prick pride priest primary prime
        primitive primrose prince princess principal principle print printer
        prior priority prism prison prisoner privacy private privilege prize
        pro probable probably probation probe problem procedure proceed
        process procession proclaim prod produce producer product production
        productive profess profession professional professor profile profit
        profitable profound profuse program programme progress prohibit
        project prolong prominent promise promote promotion prompt prone
        prong pronoun pronounce pronunciation proof prop propaganda propagate
        propel propeller proper properly property prophecy prophet
        proportion proposal propose proposition proprietor prose prosecute
        prospect prosper prosperity prosperous prostate prostrate protect
        protection protective protein protest protocol proton prototype
        protract protrude proud prove proverb provide province provincial
        provision provoke prow prowl proximity proxy prude prudent prune pry
        psalm pseudo psyche psychiatrist psychiatry psychic psycho psychology
        pub puberty public publication publicity publish publisher puck
        pucker pudding puddle puff puffin pug pull pulley pullover pulp pulpit
        pulsate pulse puma pump pumpkin pun punch punctual puncture pungent
        punish punishment punk punt puny pup pupil puppet puppy purchase pure
        purely purge purify purity purple purport purpose purr purse pursue
        pursuit purvey pus push pussy put putrid puzzle pyramid python
        quack quad quadrangle quadruple quail quaint quake qualify quality
        qualm quandary quantify quantity quantum quarantine quarrel quarry
        quart quarter quartet quartz quash quasi quaver quay queasy queen
        queer quell quench query quest question questionnaire queue quibble
        quick quickly quiet quietly quill quilt quince quinine quintet quip
        quirk quit quite quiver quiz quota quotation quote quotient
        rabbi rabbit rabble rabid race racial rack racket radar radiant
        radiate radiation radiator radical radio radish radius raffle raft
        rafter rag rage ragged raid rail railing railroad railway rain
        rainbow raincoat rainfall rainy raise raisin rake rally ram ramble
        ramp rampage rampant rampart ramrod ranch rancid rancor random rang
        range ranger rank rankle ransack ransom rant rap rapid rapidly
        rapport rapt rapture rare rarely rascal rash rasp raspberry rat rate
        rather ratify rating ratio ration rational rattle raucous ravage rave
        raven ravenous ravine ravish raw ray rayon raze razor reach react
        reaction reactive reactor read reader readily reading readjust ready
        real realism realistic reality realize really realm ream reap rear
        reason reasonable reassure rebate rebel rebellion rebound rebuild
        rebuke rebut recall recant recap recede receipt receive receiver
        recent recently reception recess recipe recipient reciprocal recite
        reckless reckon reclaim recline recognize recoil recollect recommend
        reconcile record recorder recount recover recovery recreation recruit
        rectangle rectify rector recuperate recur recycle red redden redeem
        redemption redirect redo redress reduce reduction redundant reed reef
        reek reel refer referee reference referendum refine reflect
        reflection reform refrain refresh refrigerator refuge refugee refund
        refusal refuse refute regain regal regard regardless regime regiment
        region regional register registrar registry regret regular regularly
        regulate regulation rehab rehabilitate rehearsal rehearse reign
        reimburse rein reindeer reinforce reject rejoice rejoin relapse
        relate relation relationship relative relatively relax relay release
        relegate relent relevant reliable reliance relic relief relieve
        religion religious relish reluctant rely remain remainder remains
        remake remark remarkable remedy remember remind reminder reminisce
        remiss remit remnant remodel remorse remote removal remove rename
        rend render rendezvous rendition renew renovate renown rent repair
        repay repeal repeat repel repent repercussion repertoire repetition
        replace replay replenish replica replicate reply report reporter
        repose represent representative repress reprieve reprimand reprint
        reprisal reproach reproduce reptile republic republican repudiate
        repugnant repulse repulsive reputable reputation request require
        requirement requisite rescue research resemble resent reservation
        reserve reservoir reside residence resident residual residue resign
        resilient resin resist resistance resolute resolution resolve
        resonant resonate resort resound resource respect respective
        respiration respite respond response responsibility responsible rest
        restaurant restful restitution restless restore restrain restraint
        restrict restriction result resume resurface resurrect retail retain
        retaliate retard retch retention reticent retina retinue retire
        retort retrace retract retreat retribution retrieve retro retrospect
        return reunite rev reveal revel revelation revenge revenue revere
        reverend reverse revert review revile revise revival revive revoke
        revolt revolution revolutionary revolve revolver revue reward rewind
        reword rewrite rhapsody rhetoric rheumatism rhino rhinoceros rhombus
        rhubarb rhyme rhythm rib ribbon rice rich riches rickety rid riddle
        ride rider ridge ridicule ridiculous rife rifle rift rig right
        righteous rigid rigor rigorous rim rind ring rink rinse riot rip ripe
        ripen ripple rise risk risky rite ritual rival rivalry river rivet
        roach road roam roar roast rob robber robbery robe robin robot robust
        rock rocket rocky rod rode rodent rodeo roe rogue role roll roller
        romance romantic romp roof rook rookie room roomy roost rooster root
        rope rosary rose rosin roster rosy rot rotary rotate rotation rote
        rotten rotund rouge rough roughly round roundabout rouse rout route
        routine rove row rowdy royal royalty rub rubber rubbish rubble ruby
        rucksack rudder ruddy rude rudiment rue ruffian ruffle rug rugby
        rugged ruin rule ruler rumble ruminant rummage rumor rumour rump
        rumple run runaway rung runner running runt runway rupture rural ruse
        rush rusk rust rustic rustle rusty rut ruthless rye
        sabbath saber sable sabotage sabre sac sack sacred sacrifice sad
        sadden saddle sadism safari safe safeguard safety saffron sag saga
        sage said sail sailor saint sake salad salary sale salesman salient
        saliva sallow salmon salon saloon salsa salt salty salute salvage
        salvation salve same sample sanction sanctuary sand sandal sandwich
        sandy sane sang sanity sank sap sapphire sarcasm sarcastic sardine
        sari sash sat satan satchel satellite satin satire satisfaction
        satisfactory satisfy saturate saturday saturn sauce saucepan saucer
        saucy sauna saunter sausage savage save saving savior saviour savor
        savour savory savvy saw sawdust saxophone say saying scab scabbard
        scaffold scald scale scallop scalp scalpel scam scamper scan scandal
        scanner scant scanty scar scarce scarcely scare scarecrow scarf
        scarlet scary scatter scenario scene scenery scenic scent schedule
        scheme scholar scholarship school science scientific scientist
        scintillate scissors scoff scold scoop scoot scooter scope scorch
        score scorn scorpion scotch scoundrel scour scourge scout scowl
        scramble scrap scrape scratch scrawl scream screech screen screw
        screwdriver scribble scribe scrimmage script scroll scrub scruff
        scruple scrupulous scrutinize scrutiny scuba scuffle scull sculptor
        sculpture scum scurry scurvy scuttle scythe sea seabird seafood
        seagull seal seam seamstress seance seaplane sear search season
        seasonal seat seaweed secede seclude second secondary secrecy secret
        secretary secrete section sector secular secure security sedan sedate
        sedative sedentary sediment seduce see seed seek seem seeming seep
        seesaw seethe segment segregate seize seizure seldom select selection
        self selfish selfless sell seller semantic semaphore semblance
        semester semi semicolon seminar seminary senate senator send senior
        sensation sensational sense sensible sensitive sensor sensory sensual
        sent sentence sentiment sentimental sentinel sentry separate
        separately separation september sequel sequence serene serf sergeant
        serial series serious seriously sermon serpent serum servant serve
        server service serviceable servile session set setback setting settle
        settlement settler seven seventeen seventh seventy sever several
        severe severely sew sewage sewer sex sexual shabby shack shackle
        shade shadow shadowy shady shaft shag shake shaky shale shall shallow
        sham shamble shame shameful shameless shampoo shamrock shank shanty
        shape share shark sharp sharpen sharply shatter shave shawl she sheaf
        shear sheath shed sheen sheep sheer sheet shelf shell shelter shelve
        shepherd sheriff sherry shield shift shifty shimmer shin shine
        shingle shiny ship shipment shipwreck shipyard shirk shirt shiver
        shoal shock shoddy shoe shone shook shoot shop shopper shopping shore
        short shortage shortcut shorten shortly shorts shot should shoulder
        shout shove shovel show showcase shower shown showy shrank shrapnel
        shred shrewd shriek shrill shrimp shrine shrink shrivel shroud shrub
        shrug shrunk shuck shudder shuffle shun shunt shut shutter shuttle
        shy sibling sick sicken sickle side sideboard sideline sidestep
        sidewalk sideways siege sierra sieve sift sigh sight sightseeing sign
        signal signature significance significant signify silence silent
        silhouette silica silicon silk silky sill silly silo silt silver
        silvery similar similarity similarly simmer simple simplicity
        simplify simply simulate simultaneous sin since sincere sincerely
        sinew sinful sing singe singer single singular sinister sink sinner
        sinus sip sir sire siren sirloin sister sit site situate situation
        six sixteen sixth sixty size sizzle skate skateboard skeleton skeptic
        sketch skew skewer ski skid skill skilled skillful skim skimp skin
        skinny skip skirmish skirt skit skull skunk sky skylight skyline
        skyscraper slab slack slag slain slam slander slang slant slap slash
        slate slaughter slave slavery slay sled sledge sleek sleep sleepy
        sleet sleeve sleigh slender slept slice slick slid slide slight
        slightly slim slime slimy sling slink slip slipper slippery slit
        slither sliver slobber slog slogan sloop slop slope sloppy slot sloth
        slouch slough slovenly slow slowly sludge slug sluggish sluice slum
        slumber slump slung slur slurp slush sly smack small smallpox smart
        smash smatter smear smell smelly smelt smile smirk smite smith smock
        smog smoke smoky smolder smooth smother smudge smug smuggle snack
        snag snail snake snap snapshot snare snarl snatch sneak sneer sneeze
        snicker sniff sniffle snip snipe snippet snob snoop snooze snore
        snort snout snow snowball snowfall snowflake snowman snowy snub snug
        snuggle so soak soap soapy soar sob sober soccer sociable social
        socialism socialist society sock socket sod soda sodium sofa soft
        soften softly software soggy soil sojourn solace solar sold solder
        soldier sole solely solemn solicit solid solidarity solidify solitude
        solo solstice soluble solution solve solvent somber sombre some
        somebody somehow someone something sometime sometimes somewhat
        somewhere son sonar sonata song sonic sonnet soon soot soothe
        sophisticated sophomore soprano sorcery sordid sore sorrow sorry sort
        sought soul sound soup sour source south southeast southern southwest
        souvenir sovereign sow spa space spacecraft spaceship spacious spade
        spaghetti span spangle spank spar spare spark sparkle sparrow sparse
        spasm spat spatial spatter spatula spawn speak speaker spear special
        specialist specialize specialty species specific specifically specify
        specimen speck spectacle spectacular spectator specter spectre
        spectrum speculate speech speed speedy spell spelling spend sphere
        spice spicy spider spike spill spin spinach spinal spindle spine
        spinster spiral spire spirit spirited spiritual spit spite splash
        spleen splendid splendor splendour splice splint splinter split spoil
        spoke spokesman sponge sponsor spontaneous spoof spook spooky spool
        spoon spoor sporadic spore sport sporting sportsman spot spotless
        spotlight spouse spout sprain sprang sprawl spray spread spree sprig
        sprightly spring sprinkle sprint sprite sprout spruce sprung spry
        spud spume spun spur spurious spurn spurt sputter spy squad squadron
        squalid squall squalor squander square squash squat squawk squeak
        squeal squeamish squeeze squelch squid squint squire squirm squirrel
        squirt stab stability stable stack stadium staff stag stage stagger
        stagnant stain stair staircase stake stale stalk stall stallion
        stamina stammer stamp stampede stance stand standard standby standing
        standpoint standstill stanza staple star starch stare stark starling
        starry start startle starve state stately statement static station
        stationary stationery statistic statistical statue stature status
        statute staunch stave stay stead steadfast steady steak steal stealth
        steam steamer steel steep steeple steer stem stench stencil step
        stereo stereotype sterile sterling stern stethoscope stew steward
        stick sticker sticky stiff stifle stigma stile still stilt stimulant
        stimulate stimulus sting stingy stink stint stipend stipple stipulate
        stir stirrup stitch stock stocking stocky stodgy stoic stoke stole
        stolen stolid stomach stomp stone stony stood stool stoop stop
        stoppage stopper storage store stork storm stormy story stout stove
        stow straddle straggle straight straighten strain strait strand
        strange stranger strangle strap strata strategic strategy stratify
        stratosphere straw strawberry stray streak stream streamer street
        strength strengthen strenuous stress stretch strew strict strictly
        stride strife strike striker striking string stringy strip stripe
        strive strode stroke stroll strong stronghold strongly struck
        structure struggle strum strung strut stub stubble stubborn stucco
        stuck stud student studio studious study stuff stuffy stumble stump
        stun stung stunk stunt stupendous stupid stupor sturdy stutter sty
        style stylish stylus suave sub subdivide subdue subject subjective
        subjugate sublime submarine submerge submission submit subordinate
        subpoena subscribe subscription subsequent subside subsidiary subsidy
        subsist substance substantial substitute subtle subtract suburb
        suburban subway subvert succeed success successful succession
        successor succinct succumb such suck sucker suction sudden suddenly
        suds sue suet suffer suffice sufficient suffix suffocate sugar
        suggest suggestion suicide suit suitable suitcase suite suitor sulfur
        sulk sullen sulphur sultan sultry sum summary summer summit summon
        sumptuous sun sunburn sunday sundown sunflower sunglasses sunlight
        sunny sunrise sunset sunshine super superb superficial superfluous
        superhuman superintendent superior superlative supermarket
        supernatural supersede supersonic superstition supervise supervisor
        supper supple supplement supply support suppose suppress supreme
        surcharge sure surely surf surface surge surgeon surgery surly
        surmise surmount surname surpass surplus surprise surrender
        surreptitious surrogate surround surveillance survey survive survivor
        susceptible suspect suspend suspense suspicion suspicious sustain
        sustenance swab swagger swallow swam swamp swan swap swarm swarthy
        swashbuckler swat swath sway swear sweat sweater sweaty sweep sweet
        sweeten sweetheart swell swelter swept swerve swift swig swill swim
        swimmer swindle swine swing swipe swirl swish switch swivel swollen
        swoon swoop sword swore sworn swung sycamore sycophant syllable
        syllabus symbol symbolic symbolize symmetry sympathetic sympathize
        sympathy symphony symptom synagogue synchronize syndicate syndrome
        synergy synonym synopsis syntax synthesis synthetic syphilis syringe
        syrup system systematic
        tab tabby table tablespoon tablet taboo tabular tacit tack tackle
        tacky tact tactful tactic tactical tactile tadpole taffeta tag tail
        tailor taint take tale talent talk talkative tall tallow tally talon
        tamale tambourine tame tamper tampon tan tandem tang tangent
        tangerine tangible tangle tango tank tanker tantalize tantamount
        tantrum tap tape taper tapestry tapioca tar tarantula tardy target
        tariff tarnish tarpaulin tarry tart task tassel taste tasty tatter
        tattle tattoo taught taunt taut tavern tawdry tawny tax taxi taxable
        taxation taxicab taxonomy tea teach teacher teaching teak team
        teammate teamwork teapot tear tease teaspoon teat tech technical
        technician technique technology tedious tee teem teen teenage
        teenager teeter teeth teethe telegram telegraph telepathy telephone
        telescope television tell teller telling temper temperament temperate
        temperature tempest temple tempo temporal temporary tempt temptation
        ten tenable tenacious tenant tend tendency tender tendon tenet tennis
        tenor tense tension tent tentative tenth tenuous tenure tepid term
        terminal terminate terminology termite terrace terrain terrestrial
        terrible terribly terrier terrific terrify territory terror terrorism
        terrorist terse test testament testify testimonial testimony tetanus
        tether text textbook textile texture than thank thankful thanks
        thanksgiving that thatch thaw the theater theatre theatrical thee
        theft their theirs them theme themselves then thence theology theorem
        theoretical theory therapeutic therapy there thereafter thereby
        therefore thermal thermometer thermos thesis they thick thicken
        thicket thickness thief thigh thimble thin thine thing think thinker
        thinking third thirst thirsty thirteen thirty this thistle thither
        thong thorn thorny thorough thoroughly those thou though thought
        thoughtful thousand thrall thrash thread threadbare threat threaten
        three thresh threshold threw thrice thrift thrifty thrill thrive
        throat throb throne throng throttle through throughout throw thrown
        thru thrush thrust thud thug thumb thump thunder thunderstorm
        thursday thus thwart thy thyme tiara tibia tic tick ticket tickle
        tidal tide tidy tie tier tiff tiger tight tighten tightly tile till
        tiller tilt timber time timely timer timetable timid timing tin
        tincture tinder tine tinge tingle tinker tinkle tinsel tint tiny tip
        tipple tipsy tiptoe tirade tire tired tireless tiresome tissue tit
        titan titanic titanium tithe title titter to toad toast tobacco
        toboggan today toddler toe toffee toga together toggle toil toilet
        token told tolerable tolerance tolerant tolerate toll tomahawk tomato
        tomb tomboy tome tomorrow ton tonal tone tongs tongue tonic tonight
        tonnage tonsil too took tool toot tooth toothbrush toothpaste top
        topaz topic topple topsy torch tore torment tornado torpedo torrent
        torso tort tortilla tortoise torture toss tot total totally tote
        totem totter touch touchy tough tour tourism tourist tournament
        tousle tout tow toward towards towel tower town township toxic toxin
        toy trace track tract traction tractor trade trademark trader
        tradition traditional traffic tragedy tragic trail trailer train
        trainee trainer training trait traitor tram trample trance tranquil
        transact transaction transcend transcribe transcript transfer
        transfigure transform transfusion transgress transient transistor
        transit transition transitive transitory translate translation
        translucent transmit transparent transpire transplant transport
        transpose transverse trap trapeze trash trauma traumatic travel
        traveler traverse trawl tray treacherous treachery tread treadmill
        treason treasure treasurer treasury treat treatise treatment treaty
        treble tree trek trellis tremble tremendous tremor trench trend
        trendy trepidation trespass tress trestle trial triangle tribal tribe
        tribulation tribunal tributary tribute trick trickle tricky tricycle
        trident tried trifle trigger trigonometry trill trilogy trim trinity
        trinket trio trip triple triplet tripod trite triumph triumphant
        trivia trivial troll trolley trombone troop trophy tropic tropical
        trot trouble troublesome trough troupe trouser trousers trout trowel
        truant truce truck trudge true truffle truly trump trumpet truncate
        truncheon trundle trunk truss trust trustee trustworthy truth
        truthful try tryst tsar tub tuba tube tuber tuberculosis tuck tuesday
        tuft tug tuition tulip tumble tumbler tummy tumor tumour tumult tuna
        tundra tune tungsten tunic tunnel turban turbid turbine turbo turf
        turkey turmoil turn turnip turnover turntable turpentine turquoise
        turret turtle tusk tussle tutelage tutor tuxedo twang tweak tweed
        tweet tweezers twelfth twelve twenty twice twig twilight twill twin
        twine twinge twinkle twirl twist twit twitch twitter two tycoon type
        typewriter typhoid typhoon typical typically typify typing typist
        tyranny tyrant
        udder ugly ulcer ulterior ultimate ultimately ultimatum ultra
        ultraviolet umbilical umbrella umpire unable unaffected unanimous
        unarmed unauthorized unavailable unavoidable unaware unbalanced
        unbearable unbelievable unbroken uncertain uncertainty uncle unclear
        uncomfortable uncommon unconditional unconscious unconventional
        uncover under undercoat undercover undergo undergraduate underground
        undergrowth underline underlying undermine underneath understand
        understanding undertake undertaker underwear underwrite undo undone
        undoubtedly undue undulate unduly unearned uneasy unemployed
        unemployment unequal uneven unexpected unfair unfaithful unfamiliar
        unfinished unfit unfold unfortunate unfortunately unfounded
        unfriendly unhappy unhealthy unheard uniform unify unilateral union
        unique unisex unison unit unite unity universal universe university
        unjust unkind unknown unlawful unless unlike unlikely unlimited
        unload unlock unlucky unnatural unnecessary unofficial unpack
        unpleasant unpopular unprecedented unpredictable unprepared
        unqualified unravel unreal unrealistic unreasonable unrelated
        unreliable unrest unruly unsafe unsatisfactory unscrew unseen
        unselfish unsettled unsightly unskilled unstable unsteady
        unsuccessful unsuitable unsure unsuspecting untenable unthinkable
        untidy untie until untimely untold untoward untrue unused unusual
        unveil unwanted unwell unwilling unwind unwise unworthy unwrap
        unwritten up upbeat upbringing upcoming update upgrade upheaval
        upheld uphill uphold upkeep upland uplift upon upper uppermost
        upright uprising uproar uproot upset upside upstairs upstart upstream
        uptake uptown upturn upward uranium urban urchin urge urgent urinal
        urinate urine urn us usable usage use used useful useless user usher
        usual usually usurp utensil uterus utility utilize utmost utopia
        utter utterly
        vacant vacate vacation vaccinate vaccine vacuum vagabond vagrant
        vague vaguely vain vale valentine valet valiant valid validate valley
        valor valour valuable value valve vampire van vandal vane vanguard
        vanilla vanish vanity vanquish vantage vapid vapor vapour variable
        variance variant variation varied variety various varnish vary vase
        vassal vast vat vault vaunt veal vector veer vegan vegetable
        vegetarian vegetate vegetation vehement vehicle veil vein velocity
        velvet venal vend vendor veneer venerable venerate vengeance venial
        venison venom vent ventilate venture venue veranda verb verbal
        verbatim verbose verdict verge verify vermin vernacular versatile
        verse version versus vertebra vertical vertigo verve very vessel vest
        vestibule vestige vet veteran veterinarian veto vex via viable
        viaduct vial vibrant vibrate vibration vicar vice vicinity vicious
        victim victor victorious victory video vie view viewer vigil vigilant
        vigor vigour vigorous vile villa village villain vim vine vinegar
        vineyard vintage viola violate violation violence violent violet
        violin viper viral virgin virile virtual virtually virtue virtuous
        virulent virus visa visage viscous vise visibility visible vision
        visionary visit visitor visor vista visual visualize vital vitality
        vitamin vitiate vitriol vivacious vivid vixen vocabulary vocal
        vocation vodka vogue voice void volatile volcano volley volt voltage
        voluble volume voluntary volunteer voluptuous vomit voodoo voracious
        vortex vote voter vouch vouchsafe vow vowel voyage vulgar vulnerable
        vulture
        wad waddle wade wafer waffle waft wag wage wager waggle wagon waif
        wail waist waistcoat wait waiter waitress waive wake waken walk
        walker wall wallet wallop wallow wallpaper walnut walrus waltz wan
        wand wander wane want wanton war warble ward warden wardrobe ware
        warehouse warfare warm warmth warn warning warp warrant warranty
        warren warrior wart wary was wash washable washer wasp waste wasteful
        watch watchman water waterfall waterfront watermelon waterproof
        watertight watery watt wave waver wax way wayfarer waylay wayside
        wayward we weak weaken weakness weal wealth wealthy wean weapon wear
        weary weasel weather weave web webcam website wed wedding wedge
        wedlock wednesday wee weed week weekday weekend weekly weep weevil
        weigh weight weighty weir weird welcome weld welfare well welsh welt
        welter wench wend went wept were west western wet whack whale wharf
        what whatever wheat wheedle wheel wheelchair wheeze whelp when
        whenever where whereas whereby wherein wherever whether whet which
        whichever whiff while whim whimper whimsical whine whinny whip whippet
        whir whirl whirlpool whirlwind whisk whisker whiskey whisky whisper
        whistle whit white whiten whitewash whither whittle whiz whizz who
        whoa whoever whole wholesale wholesome wholly whom whoop whooping
        whore whose why wick wicked wicker wicket wide widen widespread widow
        widower width wield wife wig wiggle wild wilderness wildlife wile will
        willing willow wilt wily win wince winch wind windmill window
        windpipe windshield windy wine wing wink winner winning winnow winsome
        winter wipe wire wireless wiring wiry wisdom wise wish wisp wistful
        wit witch witchcraft with withdraw wither withhold within without
        withstand witness witty wizard wobble woe woeful woke wolf woman womb
        won wonder wonderful wont woo wood wooden woodpecker woods woody
        woof wool woolen woollen woolly word wordy wore work workbench
        workbook worker working workman workout workshop world worldly
        worldwide worm worn worry worse worship worst worth worthless worthy
        would wound wove woven wrack wraith wrangle wrap wrapper wrath wreak
        wreath wreathe wreck wreckage wren wrench wrest wrestle wretch
        wretched wriggle wring wrinkle wrist writ write writer writhe writing
        written wrong wrongful wrote wrought wrung wry
        xenophobia xray xylophone
        yacht yak yam yank yap yard yarn yawn yea year yearly yearn yeast
        yell yellow yelp yen yeoman yes yesterday yet yew yield yodel yoga
        yogurt yoke yokel yolk yonder you young youngster your yours yourself
        yourselves youth youthful yowl yule yummy
        zany zap zeal zealot zealous zebra zenith zero zest zigzag zinc zing
        zip zipper zircon zither zodiac zombie zone zoo zoology zoom zucchini
    """),
]


def build_entries() -> list[tuple[str, int]]:
    seen: dict[str, int] = {}
    for hi, lo, blob in BANDS:
        raw_words = blob.split()
        total = max(len(raw_words) - 1, 1)
        for idx, raw in enumerate(raw_words):
            word = raw.strip().lower()
            if not word:
                continue
            if not KEY_RE.match(word):
                raise ValueError(f"Invalid English lexicon key: {word!r}")
            freq = hi - ((hi - lo) * idx) // total
            prev = seen.get(word)
            if prev is None or freq > prev:
                seen[word] = freq
    return sorted(seen.items(), key=lambda item: (-item[1], item[0]))


def main() -> int:
    check_only = "--check" in sys.argv
    entries = build_entries()
    lines = [f"{word}\t{freq}\n" for word, freq in entries]
    payload = "".join(lines).encode("utf-8")
    compressed = gzip.compress(payload, compresslevel=9)

    if len(compressed) >= MAX_COMPRESSED_BYTES:
        print(
            f"ERROR: compressed lexicon ({len(compressed)} bytes) exceeds {MAX_COMPRESSED_BYTES}",
            file=sys.stderr,
        )
        return 1

    # Sanity-check core acceptance-criteria targets are present.
    word_set = {w for w, _ in entries}
    required = {
        "the", "and", "that", "what", "with", "their", "receive", "friend",
        "because", "definitely", "separate", "tomorrow", "hello", "world",
        "don't", "can't", "it's", "i'm", "please", "thanks", "morning",
    }
    missing = required - word_set
    if missing:
        print(f"ERROR: missing required words: {sorted(missing)}", file=sys.stderr)
        return 1

    if check_only:
        if not os.path.exists(OUT_PATH):
            print(f"ERROR: missing asset {OUT_PATH}", file=sys.stderr)
            return 1
        with open(OUT_PATH, "rb") as f:
            existing = f.read()
        if existing != payload:
            print(f"ERROR: {OUT_PATH} is out of date; run generate_english_lexicon.py", file=sys.stderr)
            return 1
        print(
            f"OK: {len(entries)} English words, {len(payload)} bytes raw, "
            f"{len(compressed)} bytes gzipped"
        )
        return 0

    os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
    with open(OUT_PATH, "wb") as f:
        f.write(payload)
    print(
        f"Wrote {OUT_PATH}: {len(entries)} English words, {len(payload)} bytes raw, "
        f"{len(compressed)} bytes gzipped"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
